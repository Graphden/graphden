(ns graphden.input.offline-alias-families-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-alias-families :as families]
    [graphden.input.offline-native-links :as native]))


(deftest references-must-be-installed-together-after-the-declaration
  (let [[root owner first-id second-id] (repeatedly 4 random-uuid)
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        stamp (assoc birth :change-id (random-uuid) :change-revision 8 :created-at #inst "2026-01-02")
        a {:id first-id :fn-id owner :ref-fn-id (random-uuid)}
        b {:id second-id :fn-id owner :ref-fn-id (random-uuid)}
        event #(assoc (merge % stamp) :id (random-uuid) :binding-id (:id %))
        x (event a)
        y (event b)
        ctx {:root root :functions {owner [birth]} :versions {first-id [x] second-id [y]}
             :graph {:bindings-by-fn {owner [a b]}}}
        check #(#'families/installation % owner)]
    (is (= x (check ctx)))
    (doseq [changed [(assoc-in ctx [:versions second-id 0 :change-id] (random-uuid))
                     (assoc-in ctx [:versions first-id 0 :change-revision] 7)
                     (assoc-in ctx [:versions second-id 0 :author-id] (random-uuid))
                     (assoc-in ctx [:versions second-id 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:functions owner 0 :created-at] (:created-at stamp))
                     (assoc-in ctx [:graph :bindings-by-fn owner 0 :ref-fn-id] nil)
                     (update-in ctx [:versions second-id] conj (event b))]]
      (is (nil? (check changed))))))


(deftest child-must-retain-the-actual-archived-value
  (let [[root owner child edge slot] (repeatedly 5 random-uuid)
        row {:id edge :fn-id child :slot-id slot :value-present true :value "name"}
        birth {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01" :fn-id child}
        event (assoc (merge row birth) :binding-id edge :id (random-uuid))
        ctx {:graph {:fn-map {child {:parent-ids [owner]}} :bindings-by-fn {child [row]}}
             :root root :functions {child [birth]} :versions {edge [event]} :original-ports {child [row]}}
        check #(#'families/child-inputs? % owner child #{slot})]
    (is (check ctx))
    (is (not (check (assoc-in ctx [:versions edge 0 :value] "other"))))
    (is (not (check (assoc-in ctx [:original-ports child] []))))
    (is (not (check (assoc-in ctx [:graph :fn-map child :parent-ids] []))))
    (is (not (check (assoc-in ctx [:versions edge 0 :deleted-at] (:created-at birth)))))))


(deftest historical-list-readers-appear-at-the-operand-batch
  (let [[root owner edge a b] (repeatedly 5 random-uuid)
        birth {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-01"}
        append (assoc birth :id (random-uuid) :binding-id edge :created-at #inst "2026-01-02")
        operand #(assoc append :id (random-uuid) :item-id % :created-at #inst "2026-01-03")
        x (operand a)
        y (operand b)
        ctx {:root root :functions {owner [birth]} :versions {edge [append]}
             :graph {:bindings-by-fn {owner [{:id edge :list-append true}]}
                     :items-by-binding {edge [{:id a} {:id b}]}}
             :item-versions {a [x] b [y]}}
        check #(#'families/installation % owner)]
    (is (= (first (sort-by :id [x y])) (check ctx)))
    (is (= (check ctx) (check (update-in ctx [:graph :items-by-binding edge] reverse))))
    (doseq [changed [(assoc-in ctx [:graph :items-by-binding edge] [])
                     (assoc-in ctx [:item-versions a] [])
                     (update-in ctx [:item-versions a] conj (operand a))
                     (assoc-in ctx [:item-versions b 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:item-versions a 0 :created-at] (:created-at append))
                     (assoc-in ctx [:item-versions b 0 :author-id] "other")
                     (assoc-in ctx [:versions edge 0 :created-at] #inst "2026-01-04")
                     (update-in ctx [:versions edge 0] assoc :change-id (random-uuid) :change-revision 7)]]
      (is (nil? (check changed))))))


(deftest native-reference-path-requires-the-actual-installed-port
  (let [[owner edge old port target] (repeatedly 5 random-uuid)
        source {:id edge :ref-fn-id target :fn-id owner :slot-id old}
        step {:id edge :target-path [old] :ref-fn-id target}
        row (assoc source :scope-path [] :target-path [port] :expression-kind "ref")
        ctx {:bindings-by-id {edge source} :list-rows {edge row} :origins {[[owner []] [port]] edge}}
        check #(#'families/installed-step % step)]
    (with-redefs [native/direct-native-reader (fn [_ id writer] (when (and (= owner id) (= source writer)) port))]
      (is (= (assoc step :target-path [port]) (check ctx)))
      (doseq [changed [(dissoc ctx :origins)
                       (assoc-in ctx [:list-rows edge :ref-fn-id] (random-uuid))
                       (assoc-in ctx [:list-rows edge :scope-path] [(random-uuid)])
                       (assoc-in ctx [:bindings-by-id edge :fn-id] (random-uuid))]]
        (is (thrown? clojure.lang.ExceptionInfo (check changed)))))
    (with-redefs [native/direct-native-reader (constantly (random-uuid))]
      (is (thrown? clojure.lang.ExceptionInfo (check ctx))))))
