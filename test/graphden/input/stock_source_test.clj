(ns graphden.input.stock-source-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-source :as source]
    [graphden.input.read-view :as view]
    [graphden.input.stock-source :as stock]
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


(deftest stock-relationships-are-checked-before-their-targets-are-read
  (let [[branch root descriptor field target other] (repeatedly 6 random-uuid)
        storage {:branch-id branch}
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
        ctx {:storage storage :stock-source (stock/bind-catalog storage catalog)}
        collect #(stock/with-snapshot ctx (fn [snapshot authorize!]
                                            (view/collect snapshot root authorize!)))]
    (with-redefs [source/with-read-snapshot (fn [storage f] (f storage))
                  sp/read-entity (fn [_ _ id] {:id id :name "main"})
                  sp/read-entities (fn [_ entity ids]
                                     (swap! reads into ids)
                                     (into {} (keep (fn [row]
                                                      (when (contains? (set ids) (:id row))
                                                        [(:id row) row]))) (get @actual entity)))
                  sp/query-bounded-entities (fn [_ entity {:keys [fn-id]} _]
                                              (filterv #(contains? (set fn-id) (:fn-id %))
                                                       (get @actual entity)))]
      (is (= #{root descriptor target} (set (keys (:fns (collect))))))
      (reset! reads #{})
      (swap! actual assoc-in [:input-binding 0 :ref-fn-id] other)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable" (collect)))
      (is (= #{root} @reads))
      (reset! reads #{})
      (reset! actual (update catalog :fn-slot conj (assoc member :id (random-uuid) :slot-id other :position 1)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed stock source is unavailable" (collect)))
      (is (not (contains? @reads other))))))
