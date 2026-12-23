(ns graphden.input.offline-registry-hub-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-registry-hub :as hub]
    [graphden.packages.records.ids :as ids]))


(deftest header-history-keeps-unnumbered-reassertions-at-their-own-stamps
  (let [root (random-uuid)
        owner (ids/fn-id "app.registry" :_hub-push-response)
        port (ids/slot-id (ids/fn-id "web.http-client" :http-request) :headers)
        id (ids/binding-id owner port)
        birth {:id (random-uuid) :branch-id root :binding-id id :created-at #inst "2026-01-01"
               :fn-id owner :slot-id port :value-present true :value {:Content-Type "application/edn"}}
        later (assoc birth :id (random-uuid) :created-at #inst "2026-02-01" :change-id (random-uuid))
        versions [later birth]
        rows (mapv #(migration/path-binding {} % true) versions)
        check #(#'hub/header-birth root id %1 %2)
        plan {:additions {:input-binding [(migration/path-binding {} (assoc birth :id id) false)]
                          :input-binding-version rows}}
        additions (:additions (hub/install-push plan {:id id}))]
    (is (= birth (check versions rows)))
    (is (= (mapv #(assoc % :value {"Content-Type" "application/edn"}) rows)
           (:input-binding-version additions)))
    (is (= {"Content-Type" "application/edn"} (get-in additions [:input-binding 0 :value])))
    (is (nil? (check versions (pop rows))))
    (is (nil? (check versions (assoc-in rows [0 :change-revision] 8))))
    (doseq [changed [(assoc later :value {:Content-Type "text/plain"})
                     (assoc later :branch-id (random-uuid))
                     (assoc later :deleted-at #inst "2026-03-01")
                     (assoc later :created-at (:created-at birth))
                     (assoc later :slot-id (random-uuid))]]
      (let [history [birth changed]]
        (is (nil? (check history (mapv #(migration/path-binding {} % true) history))))))))
