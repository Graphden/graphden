(ns ^:integration graphden.versioning.storage.bounded-query-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.read-view :as view]
    [graphden.storage.postgres.util :as util]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as resolution]
    [next.jdbc :as jdbc]))


(use-fixtures :once (setup/create-container-fixture))


(defn- error-type
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))


(defn- jdbc-spy
  [calls]
  {:execute! (fn [ds sql opts]
               (swap! calls conj sql)
               (jdbc/execute! ds sql opts))
   :execute-one! (fn [ds sql opts]
                   (swap! calls conj sql)
                   (jdbc/execute-one! ds sql opts))})


(defn- input-owner!
  [storage label fields]
  (let [owner (setup/create-derived! storage {:id (random-uuid) :name label :parent-ids []})]
    (doseq [[position field] (map-indexed vector fields)]
      (setup/attach-slot! storage (:id owner) (:id field) position))
    owner))


(defn- input-fields!
  [storage field-count]
  (mapv #(setup/create-slot! storage (str "field-" %) :int) (range field-count)))


(deftest bounded-function-name-query-resolves-branch-names-before-selection
  (let [storage (setup/create-versioned-test-storage)
        home (sp/create-entity storage :ns {:name "lookup-home"})
        function (sp/create-entity storage :fn {:name "editor" :namespace-id (:id home)})
        branch (vs/create-branch! storage "lookup-source")
        feature (vs/switch-branch storage (:id branch))
        query {:namespace-id (:id home) :name "edited-editor"}]
    (sp/update-entity feature :fn (:id function) {:name "edited-editor"})
    (is (= 1 (::sp/candidate-count (meta (sp/query-bounded-entities storage :fn query 1)))))
    (is (empty? (sp/query-bounded-entities storage :fn query 1))
        "A matching name on another branch remains only a candidate")
    (is (= [(:id function)] (mapv :id (sp/query-bounded-entities feature :fn query 1))))
    (is (= :storage-error/candidate-limit
           (error-type #(sp/query-bounded-entities storage :fn query 0)))
        "Overflow never becomes absence, even for an invisible branch version")
    (binding [vs/*tombstone-delete?* true]
      (sp/delete-entity feature :fn (:id function)))
    (is (empty? (sp/query-bounded-entities feature :fn query 1)))
    (is (= [(:id function)]
           (mapv :id (sp/query-bounded-entities storage :fn
                                                {:namespace-id (:id home) :name "editor"} 1))))))


(deftest bounded-owner-query-resolves-moves-invisible-rows-tombstones-and-merges
  (let [storage (setup/create-versioned-test-storage)
        [field hidden-field deleted-field] (input-fields! storage 3)
        left (input-owner! storage "bounded-left" [field hidden-field deleted-field])
        right (input-owner! storage "bounded-right" [field])
        item (setup/bind-value! storage (:id left) (:id field) 1)
        branch (vs/create-branch! storage "bounded-source")
        feature (vs/switch-branch storage (:id branch))
        target (vs/create-branch! storage "bounded-target")
        target-view (vs/switch-branch storage (:id target))
        hidden (setup/bind-value! feature (:id left) (:id hidden-field) 8)
        deleted (setup/bind-value! feature (:id left) (:id deleted-field) 9)]
    (access/with-binding-write (:id right) (:id item)
                               #(sp/update-entity feature :input-binding (:id item) {:fn-id (:id right) :value 2}))
    (binding [vs/*tombstone-delete?* true]
      (access/with-binding-write (:id left) (:id deleted)
                                 #(sp/delete-entity feature :input-binding (:id deleted))))
    (is (= (:id left) (:fn-id (sp/read-entity (vs/unwrap storage) :input-binding (:id item))))
        "The identity's create-time owner has not moved")
    (is (= #{[(:id left) 1] [(:id right) 2]}
           (into #{} (map (juxt :fn-id :value))
                 (sp/query-entities (vs/unwrap storage) :input-binding-version
                                    {:input-binding-id (:id item)}))))
    (is (= 3 (::sp/candidate-count
               (meta (sp/query-bounded-entities storage :input-binding
                                                {:fn-id (:id left)} 3)))))
    (is (= [{:id (:id item) :value 1}]
           (mapv #(select-keys % [:id :value])
                 (sp/query-bounded-entities storage :input-binding {:fn-id (:id left)} 3))))
    (is (empty? (sp/query-bounded-entities storage :input-binding {:fn-id (:id right)} 1))
        "A matching version on another branch is only a candidate")
    (is (= #{(:id item)}
           (set (map :id (sp/query-bounded-entities feature :input-binding
                                                    {:fn-id (:id right) :value 2} 1)))))
    (is (empty? (sp/query-bounded-entities feature :input-binding
                                           {:fn-id (:id right) :value 1} 1)))
    (vs/merge-branch! target-view (:id branch))
    (is (= #{(:id item)}
           (set (map :id (sp/query-bounded-entities target-view :input-binding
                                                    {:fn-id (:id right)} 1)))))
    (is (= #{(:id hidden)}
           (set (map :id (sp/query-bounded-entities target-view :input-binding
                                                    {:fn-id (:id left)} 3)))))
    (let [roots [(:id left) (:id right)]
          authorized (atom #{})
          collect (fn [branch]
                    (:bindings (view/collect-roots branch roots
                                                   (fn [row]
                                                     (swap! authorized conj (:id row))
                                                     nil))))
          original (collect storage)
          merged (collect target-view)]
      (is (= #{(:id item)} (set (keys original))))
      (is (= #{(:id item) (:id hidden)} (set (keys merged))))
      (is (= (:id right) (get-in merged [(:id item) :fn-id])))
      (is (every? @authorized roots) "Both owners pass source authorization")
      (is (= :authz/forbidden
             (error-type #(view/collect-roots target-view roots
                                              (fn [row]
                                                (when (= (:id right) (:id row))
                                                  (throw (ex-info "Cannot read owner" {:type :authz/forbidden})))))))))
    (is (= :storage-error/unsupported-opts
           (error-type #(sp/query-entities storage :input-binding {:fn-id (:id left)} {:limit 1}))))))


(deftest candidate-overflow-refuses-before-loading-version-or-identity-payloads
  (let [storage (setup/create-versioned-test-storage)
        fields (input-fields! storage 12)
        left (input-owner! storage "bounded-overflow" fields)]
    (doseq [[position field] (map-indexed vector fields)]
      (setup/bind-value! storage (:id left) (:id field) position))
    (let [queries (atom [])]
      (binding [util/*jdbc-override* (jdbc-spy queries)]
        (is (= :storage-error/candidate-limit
               (error-type #(sp/query-bounded-entities storage :input-binding
                                                       {:fn-id (:id left)} 4)))))
      (is (= 1 (count @queries)) "One bounded candidate query; no version/payload loading")
      (let [sql (ffirst @queries)
            projection (first (str/split (or sql "") #"(?i) FROM "))]
        (is (and sql (str/includes? sql "LIMIT ?")))
        (is (str/includes? sql "DISTINCT"))
        (is (not (str/includes? projection "value")))))))


(deftest owner-batch-query-count-does-not-grow-with-the-number-of-functions
  (let [storage (setup/create-versioned-test-storage)
        field (setup/create-slot! storage "value" :int)
        owners (mapv #(input-owner! storage (str "batch-owner-" %) [field]) (range 64))
        rows (mapv #(hash-map :id (random-uuid) :fn-id (:id %) :scope-path [] :target-path [(:id field)]
                              :expression-kind "value" :value-present true :value 1) owners)
        _ (access/with-binding-creates (vs/current-branch-id storage) rows
                                       #(sp/create-entities storage :input-binding rows))
        query (fn [ids]
                (let [calls (atom [])
                      result (binding [util/*jdbc-override* (jdbc-spy calls)]
                               (sp/query-bounded-entities storage :input-binding {:fn-id ids} 64))]
                  [(count result) (count @calls)]))]
    ;; Other parallel fixtures reset the process-global chain cache when they
    ;; wipe their own DB. Keep the priming read and both counts on one local
    ;; cache so the comparison measures only batch size, not a concurrent reset.
    (binding [resolution/*branch-chain-cache* (atom {})]
      (sp/query-bounded-entities storage :input-binding {:fn-id [(:id (first owners))]} 64)
      (let [[one one-queries] (query [(:id (first owners))])
            ;; Simulate another fixture's global cache reset between reads.
            _ (resolution/invalidate-chain-cache!)
            [all all-queries] (query (mapv :id owners))]
        (is (= 1 one))
        (is (= (count rows) all))
        (is (pos? one-queries) "The JDBC spy observed actual SQL")
        (is (= one-queries all-queries) "A 64-owner batch uses the same SQL round trips")))))


(deftest structured-source-closure-batches-deep-shared-dependencies
  (let [storage (setup/create-versioned-test-storage)
        type (sp/create-entity storage :fn {:name "closure-shared" :parent-ids []})
        owners (reduce (fn [rows position]
                         (conj rows (setup/create-derived! storage
                                                           {:id (random-uuid)
                                                            :name (str "closure-depth-" position)
                                                            :parent-ids [(or (:id (peek rows)) (:id type))]})))
                       [] (range 12))
        inputs (mapv (fn [{:keys [id name]}]
                       (let [slot (sp/create-entity storage :slot {:name name :type-fn-id (:id type)})]
                         (setup/attach-slot! storage id (:id slot) 0)
                         (setup/bind-value! storage id (:id slot) 1)))
                     owners)
        collect (fn [root]
                  (let [calls (atom [])
                        authorized (atom #{})
                        result (binding [util/*jdbc-override* (jdbc-spy calls)
                                         resolution/*branch-chain-cache* (atom {})
                                         resolution/*merges-memo* (atom {})
                                         resolution/*graph-load-memo* (atom {})]
                                 (view/collect storage (:id root) (fn [row]
                                                                    (swap! authorized conj (:id row))
                                                                    nil)))]
                    {:bindings (set (keys (:bindings result)))
                     :authorized @authorized
                     :queries (count @calls)}))
        shallow (collect (first owners))
        deep (collect (peek owners))]
    (is (= #{(:id (first inputs))} (:bindings shallow)))
    (is (= (set (map :id inputs)) (:bindings deep)))
    (is (every? (:authorized deep) (map :id owners)))
    (is (pos? (:queries shallow)) "The spy observed versioned source SQL")
    (is (<= (:queries deep) (* (count owners) (:queries shallow)))
        "Reading shared dependencies costs at most one shallow collection per owner")))
