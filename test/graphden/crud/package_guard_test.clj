(ns ^:serial graphden.crud.package-guard-test
  "The package-owned write guard — the server-side answer to the
   :add poisoning: one editor click appended a literal onto
   a PACKAGE fn's own slot chain and every descendant in the
   installation inherited it until a restart's re-sync. These tests pin
   the membership contract (the `packages.owned` registry the boot sync
   fills) and the rejection wiring in the create/update cores.

   ^:serial — the guard consults a process-global registry; recording
   ids here must not interleave with another namespace's fixture
   bootstrap (which records the REAL package set)."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.entities :as entities]
    [graphden.crud.package-guard :as pkg-guard]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]))


(use-fixtures :once (setup/create-container-fixture))


(deftest membership-test
  (let [storage (setup/create-test-storage)
        pkg (sp/create-entity storage :fn {:name "pgx-owned"})
        user (sp/create-entity storage :fn {:name "pgx-mine"})]
    (owned/record-owned-ids! [(:id pkg)])
    (testing "recorded id is package-owned; anything else is not"
      (is (true? (pkg-guard/package-owned-fn? storage (:id pkg))))
      (is (false? (pkg-guard/package-owned-fn? storage (:id user))))
      (is (false? (pkg-guard/package-owned-fn? storage nil)))
      (is (false? (pkg-guard/package-owned-fn? storage (random-uuid)))))))


(defn- forbidden?
  [attempt]
  (try (attempt) false
       (catch clojure.lang.ExceptionInfo error (= :authz/forbidden (:type (ex-data error))))))


(deftest write-and-delete-rejection-test
  (let [storage (setup/create-test-storage)
        pkg (setup/create-base-fn! storage "pgx-guarded")
        pkg-id (:id pkg)
        user (sp/create-entity storage :fn {:name "pgx-mine2"})
        slot (setup/create-slot! storage "sequence" :sequence)
        _ (setup/attach-slot! storage pkg-id (:id slot) 0)
        pkg-binding (setup/bind-value! storage pkg-id (:id slot) [10])
        _ (owned/record-owned-ids! [pkg-id (:input-type-fn-id pkg)])]
    (testing "input writes follow the owner and its field record"
      (is (string? (pkg-guard/write-rejection storage :input-binding pkg-binding)))
      (is (string? (pkg-guard/write-rejection storage :slot slot)))
      (is (nil? (pkg-guard/write-rejection storage :input-binding (assoc pkg-binding :fn-id (:id user))))))

    (testing "a slot write resolves the owner through the fn-slot that declares it"
      ;; `:required` / `:description` on a base-fn's slot surface in every fn
      ;; that inherits it — the seal popover only offers the optional toggle
      ;; to the declaring fn, and the server must refuse the rest.
      (let [pkg-slot (sp/create-entity storage :slot {:name "sealed" :type-fn-id pkg-id})
            _ (sp/create-entity storage :fn-slot {:fn-id pkg-id :slot-id (:id pkg-slot) :position 1})
            user-slot (sp/create-entity storage :slot {:name "mine" :type-fn-id pkg-id})
            _ (sp/create-entity storage :fn-slot {:fn-id (:id user) :slot-id (:id user-slot) :position 0})]
        (is (string? (pkg-guard/write-rejection storage :slot pkg-slot)))
        (is (nil? (pkg-guard/write-rejection storage :slot user-slot)))
        (is (nil? (pkg-guard/write-rejection storage :slot {:id (random-uuid)}))
            "a slot no fn-slot declares has no owner to guard")
        (testing "a slot shared with a user fn stays guarded whichever junction reads first"
          ;; Slots are shared across fns; the guard used to read only the
          ;; FIRST fn-slot junction, so a user fn declaring the same slot
          ;; could be the one consulted and unlock the package's slot.
          (let [shared (sp/create-entity storage :slot {:name "shared" :type-fn-id pkg-id})]
            (sp/create-entity storage :fn-slot {:fn-id (:id user) :slot-id (:id shared) :position 1})
            (sp/create-entity storage :fn-slot {:fn-id pkg-id :slot-id (:id shared) :position 2})
            (is (string? (pkg-guard/write-rejection storage :slot shared)))
            (is (string? (pkg-guard/delete-rejection storage :slot shared)))))))

    (testing "delete of the package fn row / its binding family is rejected"
      (is (string? (pkg-guard/delete-rejection storage :fn {:id pkg-id})))
      (is (string? (pkg-guard/delete-rejection storage :input-binding pkg-binding)))
      (is (nil? (pkg-guard/delete-rejection storage :fn user)))
      (is (nil? (pkg-guard/delete-rejection storage :ns {:id (random-uuid)}))))

    (testing "apply-create-core refuses the write before touching storage"
      (doseq [owner [pkg-id (:id user)]]
        (is (forbidden? #(entities/apply-create-core
                           {:entity-type :input-binding :type-str "input-binding" :form-data {}
                            :entity-data {:fn-id owner :target-path [(:id slot)]}}
                           {:storage storage}))))
      (is (= 1 (count (sp/query-entities storage :input-binding {:fn-id pkg-id})))))

    (testing "renaming / re-describing the package fn itself is refused"
      (is (string? (pkg-guard/write-rejection storage :fn {:id pkg-id})))
      (is (nil? (pkg-guard/write-rejection storage :fn {:id (:id user)})))
      (let [result (entities/apply-update-core
                     {:entity-type :fn
                      :type-str "fn"
                      :id-uuid pkg-id
                      :form-data {}
                      :entity-data {:name "pgx-renamed"}}
                     {:storage storage})]
        (is (string? (:error result)))
        (is (= "pgx-guarded" (:name (sp/read-entity storage :fn pkg-id)))
            "the package fn kept its name")))

    (testing "apply-update-core refuses touching the package binding"
      (is (forbidden? #(entities/apply-update-core
                         {:entity-type :input-binding :type-str "input-binding" :id-uuid (:id pkg-binding)
                          :form-data {} :entity-data {:value [11]}}
                         {:storage storage})))
      (is (= [10] (:value (sp/read-entity storage :input-binding (:id pkg-binding))))))))
