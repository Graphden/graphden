(ns ^:integration ^:serial graphden.input.fresh-stock-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.input.fresh-stock :as fresh]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.records :as records]
    [graphden.storage.postgres.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.schemas :as schemas]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/container-fixture))


(defn- empty-database
  []
  (let [db (setup/create-test-storage)]
    (sp/initialize db (schemas/full-schema {:packages? true :stats? true}))
    db))


(defn- example-image
  []
  (let [db (empty-database)]
    (try
      (sp/upsert-entities db :fn (mapv #(dissoc % :kind) (records/boot-primitive-records)))
      (vs/wrap-with-versioning db "main")
      (let [source (offline/snapshot db)
            admission {:source-fingerprint (migration/fingerprint source)
                       :branch-id (get-in source [:branch 0 :id]) :owner-ids (set (map :id (:fn source)))
                       :include-generated-owners? true :package-names ["core"]}]
        (is (thrown? clojure.lang.ExceptionInfo (fresh/prepare source (dissoc admission :include-generated-owners?))))
        (fresh/prepare source admission))
      (finally (sp/close db)))))


(deftest provision-an-empty-graph-without-archived-writers
  (let [{:keys [snapshot fingerprint receipt]} (example-image)
        db (empty-database)
        attempt (fn [image pin]
                  (try (:status (fresh/install! db image pin))
                       (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (try
      (is (= {} (get-in receipt [:catalog :archive])))
      (is (not (contains? snapshot :binding)))
      (is (stock/verify-image-catalog! snapshot (:catalog receipt)))
      (doseq [changed [(assoc (:catalog receipt) :branch (random-uuid))
                       (update (:catalog receipt) :fn pop)
                       (assoc-in (:catalog receipt) [:fn 0 :name] "changed")]]
        (is (= :stock-image-mismatch
               (try (stock/verify-image-catalog! snapshot changed)
                    (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))
      (is (= :image-mismatch (attempt snapshot "wrong")))
      (is (= :image-mismatch (attempt (assoc snapshot :binding []) fingerprint)))
      (doseq [changed [(update snapshot :branch conj (assoc (first (:branch snapshot)) :id (random-uuid)))
                       (assoc-in snapshot [:fn 0 :org-id] "private")
                       (assoc snapshot :fn-version [{:id (random-uuid) :deleted-at true}])]]
        (is (= :not-fresh-stock (attempt changed (migration/fingerprint changed)))))
      (is (every? empty? (vals (offline/snapshot db))))
      (is (= :installed (attempt snapshot fingerprint)))
      (is (= :nonempty-database (attempt snapshot fingerprint)))
      (let [actual (offline/snapshot db)]
        (is (empty? (:binding actual)))
        (is (= fingerprint (migration/fingerprint (select-keys actual (keys snapshot))))))
      (finally (sp/close db)))))
