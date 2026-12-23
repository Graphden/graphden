(ns graphden.input.offline-declared-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-declared-aliases :as declared]
    [graphden.input.source-env-routes :as env]))


(deftest unnumbered-declaration-must-match-the-copied-membership
  (let [[owner input slot original id root] (repeatedly 6 random-uuid)
        member {:id id :slot-id slot :fn-id input :position 1}
        source {:id (random-uuid) :branch-id root :change-id (random-uuid) :author-id "original"
                :created-at #inst "2026-01-01" :fn-id owner :slot-id slot :fn-slot-id original :position 1}
        copy (assoc source :id (random-uuid) :fn-id input :fn-slot-id id)
        ctx {:root root :memberships {id {:id original :fn-id owner}} :histories {:fn-slot {original [source]}}}
        check (fn [versions] (#'declared/declaration (assoc ctx :member-events {id versions}) owner member))]
    (is (= copy (check [copy])))
    (is (nil? (check [copy copy])))
    (doseq [[k v] [[:author-id "changed"] [:slot-id (random-uuid)] [:change-id (random-uuid)]
                   [:position 2] [:change-revision 1] [:deleted-at #inst "2026-01-02"]]]
      (is (nil? (check [(assoc copy k v)]))))))


(deftest each-snapshot-must-cover-all-and-only-the-reachable-paths
  (let [[owner slot edge other] (repeatedly 4 random-uuid)
        entry {:slot-id slot :ext-name :n}
        reader {:slot-id slot :uses [edge]}
        route {:scope-path [edge] :target-path [slot]}
        check (fn [paths] (#'declared/matches? {} owner [entry] {} paths))]
    (with-redefs [env/supplied-reader-ownership (fn [_ _ _] {:readers [reader]})]
      (is (check [route]))
      (is (not (check [])))
      (is (not (check [route route])))
      (is (not (check [(assoc route :scope-path [other])])))
      (is (not (check [(assoc route :target-path [other])]))))))
