(ns graphden.input.offline-mounted-inputs-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths]))


(deftest a-mounted-selector-needs-a-recognizable-forwarded-field
  (let [[owner via field target] (repeatedly 4 random-uuid)
        row (paths/project owner field [[via] [target]])
        port (mounted/forwarded row)]
    (is (callback/generated-forwarding? port))
    (is (= (dissoc row :id) (dissoc port :id)))
    (is (thrown? clojure.lang.ExceptionInfo (mounted/forwarded (assoc row :value-present true))))))


(deftest replacing-a-forwarding-source-retains-every-selector
  (let [[handler binding route record a b c old new keep-id] (repeatedly 10 random-uuid)
        decl {:id handler :constraint (callback/declaration binding route record #{a b c} {a old b old c keep-id})}
        attach #(#'mounted/attach-claims #{old} % decl)]
    (is (thrown? clojure.lang.ExceptionInfo (attach {a new})))
    (is (= {a new b new c keep-id} (last (first (callback/entries (attach {a new b new}))))))))
