(ns graphden.input.offline-registry-versions-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-registry-versions :as versions]))


(deftest optional-spec-keeps-the-archived-target-and-does-not-inject-a-default
  (let [[owner input nested field source] (repeatedly 5 random-uuid)
        index {:fields {field {:id field :name "spec" :required true :source-slot-id source
                               :type-fn-id (random-uuid)}}}
        leaves {:spec [{:address [[owner [nested]] [field]]}]}
        {:keys [member rows slot]} (#'versions/argument index owner input leaves :spec 3)]
    (is (not= field (:id slot)))
    (is (false? (:required slot)))
    (is (nil? (:source-slot-id slot)))
    (is (not (contains? member :input-default)))
    (is (= (:id slot) (:slot-id member)))
    (is (= [[nested] [field] [(:id slot)]]
           ((juxt :scope-path :target-path :projection-path) (first rows))))))


(deftest two-package-names-from-different-caller-scopes-are-not-interchangeable
  (let [[owner edge source field] (repeatedly 4 random-uuid)
        row {:id (random-uuid) :fn-id owner :scope-path [edge (random-uuid)]
             :expression-kind "projection" :projection-scope-path [] :projection-path [source]}
        idx {:fields {source {:name "pkg-name"}}}
        complete #(#'versions/delivery idx {:pkg-name field} [[owner [edge] :pkg-name] [row %]])
        copy (assoc row :id (random-uuid) :scope-path [edge (random-uuid)])]
    (is (= [field] (get-in (complete copy) [:move 1 :target-path])))
    (is (thrown? clojure.lang.ExceptionInfo (complete (assoc copy :projection-scope-path [edge]))))))
