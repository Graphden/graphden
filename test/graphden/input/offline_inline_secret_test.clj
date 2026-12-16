(ns graphden.input.offline-inline-secret-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-inline-secret :as secret]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest list-aliases-are-authenticated-by-the-original-reader
  (let [owner @#'secret/shape
        predicate @#'secret/predicate
        target (ids/fn-id "app.secrets" :_shape-secret-fn-id)
        slot (ids/slot-id target :fn-row)
        [row backend pred] (repeatedly 3 random-uuid)
        site (fn [id] {:slot-id id :uses [(random-uuid)]})
        graph {:binding-by-fn-slot {[predicate @#'secret/leaf] {:id @#'secret/leaf-writer}}}
        run (fn [n reader]
              (with-redefs [routes/reference-reader-index
                            (fn [& _] {:complete? true :readers-by-origin {{:binding-id @#'secret/leaf-writer} [(site row)]}})
                            surface/surface-entries
                            (fn [_ _]
                              (map (fn [[id name]] {:slot-id id :ext-name name})
                                   [[slot :item] [row :fn-row] [backend :storage-query] [pred :item]]))
                            routes/absent-reader-ownership
                            (fn [_ id]
                              {:readers (if (= id owner)
                                          (concat (repeatedly n #(assoc (site slot) :fn-id reader))
                                                  (repeatedly 4 #(site row)) [(site backend)])
                                          [(site pred)])})]
                (#'secret/list-reads graph {})))]
    (is (= 10 (count (run 3 target))))
    (is (= 11 (count (run 4 target))))
    (is (thrown? clojure.lang.ExceptionInfo (run 4 (random-uuid))))
    (is (thrown? clojure.lang.ExceptionInfo (run 5 target)))))
