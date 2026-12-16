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


(deftest cleanup-uses-the-same-path-for-delete-and-warning
  (let [owner (ids/fn-id "app.secrets" :_delete-secret-vault-cleanup)
        [slot edge body failure log field binding] (repeatedly 7 random-uuid)
        source [[owner []] [slot]]
        call [[owner []] [body]]
        target [[owner [log]] [field]]
        reads {:body {:slot-id body :id edge} :failure {:slot-id failure}
               :log {:scope-path [log] :target-path [field] :id binding}}
        a {:status :checked :fn-id owner
           :public-input {:routes {[:path] {:kind :input-field :address source}}}
           :closures {call {:parameters [] :captures [{:role :capture :from [[owner [edge]] [slot]] :source source}]}
                      [[owner []] [failure]] {:parameters [:exception]}}
           :scopes {[log] {:bindings {target {:binding-id binding :reference {:source source}}}}}}
        valid? #(#'secret/same-cleanup? % slot reads nil)]
    (is (valid? a))
    (is (not (valid? (assoc-in a [:scopes [log] :bindings target :reference :source] target))))
    (is (not (valid? (assoc-in a [:closures call :captures 0 :source] target))))
    (is (not (valid? (assoc-in a [:public-input :routes [:log :path]] {:kind :input-field :address target}))))
    (is (not (valid? (assoc-in a [:closures [[owner []] [failure]] :parameters] [:path]))))))
