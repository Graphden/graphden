(ns graphden.input.offline-alias-families-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-alias-families :as families]))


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
