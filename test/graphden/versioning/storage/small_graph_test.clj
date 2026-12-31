(ns ^:integration graphden.versioning.storage.small-graph-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.structured-run :as run]
    [graphden.executor.runtime :as runtime]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.postgres.util :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as resolution]
    [graphden.versioning.storage.small-graph :as small]
    [next.jdbc :as jdbc]))


(use-fixtures :once (setup/create-container-fixture))


(defn- graph-shape
  [graph]
  (-> (select-keys graph [:fns :fn-slots :input-bindings])
      (update :fn-slots set) (update :input-bindings set)))


(defn- compare-graph
  [storage root hints]
  (let [expected (sp/resolve-execution-graph storage root)
        actual (small/resolve-hinted (vs/unwrap storage) (:branch-id storage) root hints)]
    (is (= (graph-shape expected) (graph-shape actual)))
    actual))


(defn- declare-input!
  [storage owner field]
  (let [input (:id (sp/create-entity storage :fn {:name (str "contract-" owner)}))]
    (sp/create-entity storage :fn-slot {:fn-id input :slot-id field :position 0})
    (binding [access/*package-input-types* {owner input}]
      (sp/update-entity storage :fn owner {:input-type-fn-id input}))))


(deftest branch-moves-merges-tombstones-and-identity-only-rows
  (let [storage (setup/create-versioned-test-storage)
        base (vs/unwrap storage)
        root (:id (sp/create-entity storage :fn {:name "small-root"}))
        target (:id (sp/create-entity storage :fn {:name "small-target"}))
        bare (:id (sp/create-entity base :fn {:name "identity-only"}))
        slot (:id (sp/create-entity storage :slot {:name "arg" :type-fn-id bare}))
        membership (sp/create-entity storage :fn-slot {:fn-id root :slot-id slot :position 0})
        _ (declare-input! storage root slot)
        binding-row (setup/create-input! storage root [slot] {:expression-kind "ref" :value-present false
                                                              :ref-fn-id target})
        feature (vs/switch-branch storage (:id (vs/create-branch! storage "small-feature")))
        merged (vs/switch-branch storage (:id (vs/create-branch! storage "small-merged")))]
    (try
      (let [extra (:id (sp/create-entity base :slot {:name "bare-slot" :type-fn-id bare}))]
        (sp/create-entity base :fn-slot {:fn-id root :slot-id extra :position 1}))
      (compare-graph storage root #{root})
      (access/with-binding-write root (:id binding-row)
                                 #(sp/update-entity feature :input-binding (:id binding-row)
                                                    {:expression-kind "value" :value-present true :value nil :ref-fn-id nil}))
      (sp/update-entity feature :fn-slot (:id membership) {:position 3})
      (testing "fresh owners and nil bindings replace stale hints"
        (let [graph (compare-graph feature root #{root})]
          (is (= #{(:id binding-row)} (set (map :id (:input-bindings graph)))))
          (is (true? (:value-present (first (:input-bindings graph)))))))
      (binding [vs/*tombstone-delete?* true]
        (access/with-binding-write root (:id binding-row)
                                   #(sp/delete-entity feature :input-binding (:id binding-row))))
      (compare-graph feature root #{root target})
      (vs/merge-branch! merged (:branch-id feature))
      (compare-graph merged root #{root})
      (compare-graph storage root #{root})
      (finally (sp/close storage)))))


(deftest advisory-selection-is-bounded-and-does-not-read-values
  (is (= #{1 2} (small/hinted-ids {1 #{2} 2 #{}} 1)))
  (is (nil? (small/hinted-ids {1 #{2}} 1)))
  (is (nil? (small/hinted-ids {} 1)))
  (is (nil? (small/hinted-ids (into {} (map (fn [id] [id (if (< id 100) #{(inc id)} #{})]))
                                    (range 101)) 0))))


(defn- measured
  [f]
  (let [rows (atom 0) calls (atom 0)
        observe (fn [execute one? ds query opts]
                  (let [result (execute ds query opts)]
                    (swap! calls inc)
                    (swap! rows + (if one? (if result 1 0) (count result)))
                    result))
        result (binding [pg/*jdbc-override*
                         {:execute! (partial observe jdbc/execute! false)
                          :execute-one! (partial observe jdbc/execute-one! true)}]
                 (f))]
    {:result result :rows @rows :calls @calls}))


(deftest free-argument-surface-stays-fresh-without-loading-unrelated-branch-rows
  (let [storage (setup/create-versioned-test-storage)
        root (:id (sp/create-entity storage :fn {:name "small-free"}))
        slot (:id (sp/create-entity storage :slot {:name "input" :type-fn-id (ids/primitive-fn-id :any)}))
        _ (sp/create-entity storage :fn-slot {:fn-id root :slot-id slot :position 0})
        ctx {:storage storage}
        hinted (assoc ctx :compile-deps (atom {:forward-deps {root #{(ids/primitive-fn-id :any)} (ids/primitive-fn-id :any) #{}}}))]
    (try
      (sp/upsert-entities (vs/unwrap storage) :fn
                          (mapv (fn [n] {:id (random-uuid) :name (str "unrelated-" n)}) (range 200)))
      (let [old (measured #(run/free-arg-facts ctx root))
            fresh (measured #(run/free-arg-facts hinted root))]
        (is (= (:result old) (:result fresh)))
        (is (= :input (get-in fresh [:result :entries 0 :ext-name])))
        (is (< (:rows fresh) 40) "Small graph reads stay independent of unrelated identities")
        (is (< (:rows old) 40) "Unhinted input reads are bounded too"))
      (declare-input! storage root slot)
      (setup/create-input! storage root [slot] {:expression-kind "value" :value-present true :value false})
      (let [inputs (:input-bindings (compare-graph storage root #{root}))]
        (is (= [true] (mapv :value-present inputs)))
        (is (= [false] (mapv :value inputs))))
      (finally (sp/close storage)))))


(deftest stale-small-hint-falls-back-before-expanding-a-large-closure
  (let [storage (setup/create-versioned-test-storage)
        parents (mapv (fn [n] {:id (random-uuid) :name (str "large-parent-" n)}) (range 129))]
    (try
      (sp/upsert-entities (vs/unwrap storage) :fn parents)
      (let [root (:id (sp/create-entity storage :fn
                                        {:name "grown-root" :parent-ids (mapv :id parents)}))
            attempt (measured #(small/resolve-hinted (vs/unwrap storage) (:branch-id storage)
                                                     root #{root}))]
        (is (nil? (:result attempt)))
        (is (< (:calls attempt) 20) "One bounded attempt, not one request per parent")
        (is (= 130 (count (:fns (sp/resolve-execution-graph storage root))))))
      (finally (sp/close storage)))))


(deftest inherited-renames-and-optionality-use-the-same-public-surface
  (let [storage (setup/create-versioned-test-storage)
        base (setup/create-base-fn! storage "rename-parent")
        parent (:id base)
        child (:id (setup/create-composed-fn! storage "rename-child" parent))
        source (:id (sp/create-entity storage :slot {:name "original" :type-fn-id (ids/primitive-fn-id :any)
                                                     :required true}))
        impl (fn [args _] (runtime/resolve-arg args :original))
        ctx {:storage storage :base-fns (setup/native-implementation! base
                                                                      {:original :any} :any impl)}
        hinted (assoc ctx :compile-deps (atom {:forward-deps {child #{parent} parent #{}}}))]
    (try
      (setup/attach-slot! storage parent source 0)
      (let [rename (setup/create-input! storage child [source] {:public-name "visible" :value-present false})
            expected (run/free-arg-facts ctx child)
            actual (run/free-arg-facts hinted child)]
        (is (= expected actual))
        (is (= [{:ext-name :visible :slot-id source :optional? false :captured? nil :via nil}]
               (:entries actual)))
        (access/with-binding-write child (:id rename)
                                   #(sp/update-entity storage :input-binding (:id rename)
                                                      {:expression-kind "value" :value-present true :value nil :public-name nil})))
      (let [inputs (:input-bindings (compare-graph storage child #{child}))]
        (is (= [true] (mapv :value-present inputs)))
        (is (= [nil] (mapv :value inputs))))
      (finally (sp/close storage)))))


(deftest cycle-checks-walk-small-closures-and-fall-back-without-changing-the-verdict
  (let [storage (setup/create-versioned-test-storage)
        a (:id (sp/create-entity storage :fn {:name "ancestor"}))
        b (:id (sp/create-entity storage :fn {:name "middle" :parent-ids [a]}))
        c (:id (sp/create-entity storage :fn {:name "leaf" :parent-ids [b]}))
        reads (atom 0)
        read-all resolution/resolve-execution-graph-batch
        check! (fn []
                 (sp/validate-no-dependency-cycle! storage c a)
                 (is (thrown? clojure.lang.ExceptionInfo (sp/validate-no-dependency-cycle! storage a c))))]
    (with-redefs [resolution/resolve-execution-graph-batch (fn [base id branch]
                                                             (swap! reads inc)
                                                             (read-all base id branch))]
      (check!)
      (is (zero? @reads))
      (with-redefs [small/resolve-hinted (constantly nil)]
        (check!)
        (is (= 2 @reads))))))


(deftest editing-function-flags-retains-only-the-current-input
  (let [storage (setup/create-versioned-test-storage)
        input (:id (sp/create-entity storage :fn {:name "flag-contract"}))
        owner (:id (sp/create-entity storage :fn {:name "flag-owner"}))
        read-owner #(sp/read-entity storage :fn owner)]
    (binding [access/*package-input-types* {owner input}]
      (sp/update-entity storage :fn owner {:input-type-fn-id input}))
    (doseq [patch [{:lambda-params ["item"]} {:branch-local? true} {:branch-local? false} {:lambda-params []}]]
      (sp/update-entity storage :fn owner patch)
      (is (= input (:input-type-fn-id (read-owner))))
      (is (= patch (select-keys (read-owner) (keys patch)))))
    (is (thrown? clojure.lang.ExceptionInfo
          (sp/update-entity storage :fn owner {:lambda-params [] :input-type-fn-id owner})))
    (is (= input (:input-type-fn-id (read-owner))))))


(deftest batched-function-tombstones-preserve-input-and-branch-boundaries
  (let [storage (setup/create-versioned-test-storage)
        base (vs/unwrap storage)
        parent (:id (sp/create-entity storage :fn {:name "batch-parent"}))
        input (:id (sp/create-entity storage :fn {:name "batch-input"}))
        child (:id (sp/create-entity storage :fn {:name "batch-child" :parent-ids [parent]}))
        _ (binding [access/*package-input-types* {child input}]
            (sp/update-entity storage :fn child {:input-type-fn-id input}))
        branch (vs/switch-branch storage (:id (vs/create-branch! storage "batch-delete")))]
    (binding [vs/*tombstone-delete?* true]
      (is (= 2 (sp/delete-entities branch :fn [child parent child (random-uuid)])))
      (is (zero? (sp/delete-entities branch :fn [child parent]))))
    (is (empty? (sp/read-entities branch :fn [child parent])))
    (is (= input (:input-type-fn-id (sp/read-entity storage :fn child))))
    (let [versions (sp/query-entities base :fn-version {:branch-id (:branch-id branch)})
          by-owner (into {} (map (juxt :fn-id identity)) versions)]
      (is (= 2 (count versions)))
      (is (= #{child parent} (set (keys by-owner))))
      (is (every? :deleted-at versions))
      (is (apply = (map :deleted-at versions)) "both tombstones belong to one batch")
      (is (= input (:input-type-fn-id (by-owner child)))))))
