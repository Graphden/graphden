(ns graphden.input.access-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.access :as access]))


(deftest creation-requires-an-exact-row-and-live-writer
  (let [branch (random-uuid)
        row {:id (random-uuid) :org-id "acme" :fn-id (random-uuid) :value "x"}
        version {:id (random-uuid) :branch-id branch :fn-id (:fn-id row) :input-binding-id (:id row) :value "x"}
        check #(access/authorized-creation? branch :input-binding %)
        expired (access/with-binding-creates branch [row]
                                             (fn []
                                               (is (check row))
                                               (is (not (check {})))
                                               (is (not (check (assoc row :org-id "other"))))
                                               (is (not (access/authorized-creation? (random-uuid) :input-binding row)))
                                               (is (access/authorized-creation? branch :input-binding-version version))
                                               (is (not (access/authorized-creation? branch :input-binding-version (assoc version :value "y"))))
                                               (is (not @(future (check row))))
                                               (bound-fn [] (check row))))]
    (is (not (expired)))
    (is (not (check row)))))
