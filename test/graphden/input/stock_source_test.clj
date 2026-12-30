(ns ^:serial graphden.input.stock-source-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-source :as source]
    [graphden.input.read-view :as view]
    [graphden.input.stock-source :as stock]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.versioning.storage.core :as versioned]))


(deftest stock-catalog-cannot-authorize-a-request-or-another-branch
  (let [branch (random-uuid)
        storage {:branch-id branch}
        catalog {:branch branch :fn [{:id (random-uuid)}] :slot [] :fn-slot [] :input-binding []}
        ctx {:storage storage :stock-source (stock/bind-catalog storage catalog)}
        opened (atom 0)
        collect (fn [_ _] :authorized)]
    (with-redefs [source/with-read-snapshot (fn [storage f] (swap! opened inc) (f storage))
                  sp/read-entity (fn [_ _ id] {:id id :name "main"})]
      (binding [tenancy/*current-principal* {:authenticated? true}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable"
              (stock/with-snapshot ctx collect))))
      (with-redefs [versioned/current-branch-id (constantly (random-uuid))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable"
              (stock/with-snapshot ctx collect))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable"
            (stock/with-snapshot (assoc ctx :storage {:branch-id branch :different-store true}) collect)))
      (is (zero? @opened))
      (is (= :authorized (stock/with-snapshot ctx collect)))
      (is (= 1 @opened)))))


(deftest stock-application-reads-main-for-another-branch-on-the-same-backend
  (let [main (random-uuid)
        child (random-uuid)
        backend (Object.)
        storage (versioned/->VersionedStorage backend main)
        child-storage (versioned/->VersionedStorage backend child)
        catalog (stock/bind-catalog storage {:branch main :fn [{:id (random-uuid)}]
                                             :slot [] :fn-slot [] :input-binding []})
        opened (atom [])
        collect (fn [snapshot _] (versioned/current-branch-id snapshot))]
    (with-redefs [source/with-read-snapshot (fn [storage f] (swap! opened conj storage) (f storage))
                  sp/read-entity (fn [_ _ id] {:id id :name "main"})]
      (is (= main (stock/with-shared-application-snapshot {:storage child-storage} catalog collect)))
      (binding [tenancy/*current-principal* {:authenticated? true}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable"
              (stock/with-shared-application-snapshot {:storage child-storage} catalog collect))))
      (let [other-storage (versioned/->VersionedStorage (Object.) child)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable"
              (stock/with-shared-application-snapshot {:storage other-storage} catalog collect))))
      (is (= [storage] @opened))
      (let [cache (fn [_ authorize!] (::stock/factories (meta authorize!)))
            main-cache (stock/with-snapshot {:storage storage :stock-source catalog} cache)
            fresh (stock/bind-catalog storage {:branch main :fn (vals (:fns catalog))
                                               :slot [] :fn-slot [] :input-binding []})]
        (is (some? main-cache))
        (is (identical? main-cache (stock/with-shared-application-snapshot {:storage child-storage} catalog cache)))
        (is (not (identical? main-cache (stock/with-snapshot {:storage storage :stock-source fresh} cache))))))))


(deftest branch-local-http-server-is-limited-to-the-installed-listener
  (let [branch (random-uuid)
        storage {:branch-id branch}
        server {:id (random-uuid) :name "renamed" :branch-local? true :parent-ids []}
        unrelated (assoc server :id (random-uuid))
        catalog {:branch branch :fn [server unrelated] :slot [] :fn-slot [] :input-binding []}
        ctx {:storage storage :stock-source (stock/bind-installation storage catalog
                                                                     {:base-fns (with-meta {} {::owned/native-signatures {(:id server) {:boot-access :listener}}})})}]
    (with-redefs [source/with-read-snapshot (fn [storage f] (f storage))
                  sp/read-entity (fn [_ _ id] {:id id :name "main"})]
      (stock/with-listener-snapshot
        ctx
        (fn [_ listener! application!]
          (is (nil? (listener! server)))
          (is (thrown? clojure.lang.ExceptionInfo (application! server)))
          (doseq [row [unrelated (assoc server :org-id "tenant") (assoc server :name "other")
                       (assoc server :return-type-fn-id (random-uuid))]]
            (is (thrown? clojure.lang.ExceptionInfo (listener! row)))))))))


(deftest exact-public-deployment-setting-reader-remains-available-in-stock-application
  (let [branch (random-uuid)
        storage {:branch-id branch}
        reader {:id (random-uuid) :name "renamed" :branch-local? true :parent-ids []}
        unrelated (assoc reader :id (random-uuid))
        catalog {:branch branch :fn [reader unrelated] :slot [] :fn-slot [] :input-binding []}
        ctx {:storage storage :stock-source (stock/bind-installation storage catalog
                                                                     {:base-fns (with-meta {} {::owned/native-signatures {(:id reader) {:boot-access :settings}}})})}
        authorize (fn [row] (stock/with-snapshot ctx (fn [_ authorize!] (authorize! row))))]
    (with-redefs [source/with-read-snapshot (fn [storage f] (f storage))
                  sp/read-entity (fn [_ _ id] {:id id :name "main"})]
      (is (nil? (authorize reader)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable" (authorize unrelated)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable"
            (authorize (assoc reader :return-type-fn-id (random-uuid)))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable"
            (authorize (assoc reader :org-id "another-org")))))))


(deftest stock-relationships-are-checked-before-their-targets-are-read
  (let [[branch root descriptor field target other] (repeatedly 6 random-uuid)
        storage (versioned/->VersionedStorage (Object.) branch)
        original-binding {:id (random-uuid) :fn-id root :scope-path [] :target-path [field]
                          :expression-kind "ref" :ref-fn-id target :value-present false}
        member {:id (random-uuid) :fn-id descriptor :slot-id field :position 0}
        catalog {:branch branch
                 :fn [{:id root :input-type-fn-id descriptor} {:id descriptor} {:id target}]
                 :slot [{:id field :name "child"}]
                 :fn-slot [member]
                 :input-binding [original-binding]}
        actual (atom catalog)
        reads (atom #{})
        queries (atom 0)
        ctx {:storage storage :stock-source (stock/bind-catalog storage catalog)}
        collect #(stock/with-snapshot ctx (fn [snapshot authorize!]
                                            (view/collect snapshot root authorize!)))]
    (with-redefs [source/with-read-snapshot (fn [_ f] (f {:branch-id branch}))
                  sp/read-entity (fn [_ _ id] {:id id :name "main"})
                  sp/read-entities (fn [_ entity ids]
                                     (swap! queries inc)
                                     (swap! reads into ids)
                                     (into {} (keep (fn [row]
                                                      (when (contains? (set ids) (:id row))
                                                        [(:id row) row]))) (get @actual entity)))
                  sp/query-bounded-entities (fn [_ entity {:keys [fn-id]} _]
                                              (swap! queries inc)
                                              (filterv #(contains? (set fn-id) (:fn-id %))
                                                       (get @actual entity)))]
      (is (= #{root descriptor target} (set (keys (:fns (collect))))))
      (let [per-pass @queries
            twice (fn [snapshot authorize!]
                    (dotimes [_ 2]
                      (is (= #{root descriptor target} (set (keys (:fns (view/collect snapshot root authorize!))))))))]
        (dotimes [_ 2]
          (reset! queries 0)
          (stock/with-shared-application-snapshot ctx (:stock-source ctx) twice)
          (is (= per-pass @queries) "One physical read per group in each application snapshot")))
      (reset! reads #{})
      (swap! actual assoc-in [:input-binding 0 :ref-fn-id] other)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable" (collect)))
      (is (= #{root} @reads))
      (reset! reads #{})
      (reset! actual (update catalog :fn-slot conj (assoc member :id (random-uuid) :slot-id other :position 1)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable" (collect)))
      (is (not (contains? @reads other))))))


(deftest a-structured-installation-rejects-archived-bindings
  (let [branch (random-uuid)
        rows {:branch branch :fn [{:id (random-uuid)}] :slot [] :fn-slot [] :input-binding []}]
    (is (stock/bind-catalog {} (assoc rows :archive {})))
    (is (thrown? clojure.lang.ExceptionInfo (stock/bind-catalog {} (assoc rows :archive {(random-uuid) "digest"}))))))


(deftest installed-batches-compare-complete-rows-by-identity
  (let [a {:id (random-uuid) :constraint [1.00M]}
        b {:id (random-uuid) :constraint [:int]}
        expected {(:id a) a (:id b) b}
        same? #(#'stock/same-rows? :fn expected %)]
    (is (same? [b (assoc a :description nil)]))
    (is (not (same? [a a])))
    (is (not (same? [a b b])))
    (is (not (same? [b])))
    (is (not (same? [a (assoc b :id (random-uuid))])))
    (is (not (same? [b (assoc a :constraint [1.0M])])))
    (is (not (same? [a (assoc b :constraint '(:int))])))))
