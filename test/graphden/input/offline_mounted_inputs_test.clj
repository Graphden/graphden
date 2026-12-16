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


(deftest only-equivalent-frozen-dependencies-share-a-successful-check
  (let [owner (random-uuid)
        child (random-uuid)
        seen (atom [])
        check! (#'mounted/check-on-change
                 (fn [id frozen]
                   (swap! seen conj id)
                   (when (:invalid frozen) (throw (ex-info "Rejected" {})))))
        frozen {:snapshot-id (random-uuid) :bindings {child {:value [1]}}}]
    (check! owner frozen)
    (check! owner (assoc frozen :snapshot-id (random-uuid)))
    (is (= [owner] @seen))
    (check! child frozen)
    (check! owner (assoc-in frozen [:bindings child :value] '(1)))
    (check! owner (assoc frozen :markers {:secret {}}))
    (is (= [owner child owner owner] @seen))
    (dotimes [_ 2]
      (is (thrown? clojure.lang.ExceptionInfo (check! owner (assoc frozen :invalid true)))))
    (is (= 6 (count @seen)))))
