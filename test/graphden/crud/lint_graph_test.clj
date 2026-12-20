(ns ^:integration graphden.crud.lint-graph-test
  "The graph lint over a LIVE branch, end to end through storage: two
   fn-defs written through the CRUD layer that duplicate each other show
   up in `lint.graph/lint-branch`; a suppression entry shaped the way the
   Lint panel stores it (`lint-suppressions` const, `[{:rule :fn-ids}]`)
   hides the finding; a third copy changes the key and brings it back.

   The unit tests pin the translation over hand-built rows; this is the
   only place the real snapshot (`cached-or-load-graph`, org-sliced,
   branch-resolved) and the real `packages.owned` predicate are
   exercised together."
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.entities :as entities]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.types-api :as types-api]
    [graphden.executor.test-setup :as setup]
    [graphden.input.authoring-principal :as principal]
    [graphden.lint.core :as lint]
    [graphden.lint.graph :as lg]
    [graphden.packages.owned :as owned]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]))


(def ^:dynamic *graph* nil)


(use-fixtures :once
  (setup/create-container-fixture)
  ;; CRUD recompilation needs the production-shaped computed registry, not
  ;; the unswept seed from a plain golden clone. Keep epoch healing and close.
  (ga/fixture "graphden.crud.lint-graph-test")
  (fn [f]
    (let [graph ga/*bootstrap*]
      (binding [*graph* graph]
        (try
          (principal/with-standalone-request
            {:auth-provider (auth/single-token-provider "lint-test")}
            {:headers {"authorization" "Bearer lint-test"}} f)
          (finally (setup/close-graph! graph)))))))


(defn- fn-id-by-name
  [storage nm]
  (:id (first (sp/query-entities storage :fn {:name nm}))))


(defn- slot-id
  [storage fn-id slot-name]
  (let [slot-ids (map :slot-id (sp/query-entities storage :fn-slot {:fn-id fn-id}))
        slots (sp/read-entities storage :slot (vec slot-ids))]
    (some (fn [[id s]] (when (= slot-name (:name s)) id)) slots)))


(defn- bind-field!
  [ctx storage parent fid field expression]
  (if (:stock-source ctx)
    (let [command (merge {:fn-id fid :path [field]} expression)
          preview (bind/preview ctx command)]
      (bind/bind! ctx (assoc command :expected-state (:expected-state preview))))
    (entities/create-entity "binding"
                            (merge {:fn-id fid :slot-id (slot-id storage parent field)}
                                   (when (contains? expression :value) {:value-present true}) expression) ctx)))


(defn- make-probe!
  "Three bound fields reach the duplicate warning threshold. The match
   literal keeps independent test groups apart."
  [ctx storage nm pattern]
  (let [parent (fn-id-by-name storage "str-replace")
        fid (:id (entities/create-entity "fn" {:name nm :parent-ids [parent]} ctx))]
    (doseq [[field value] [["string" "sample"] ["match" pattern] ["replacement" "x"]]]
      (bind-field! ctx storage parent fid field {:value value}))
    fid))


(defn- change-pattern!
  [ctx storage fid]
  (if (:stock-source ctx)
    (let [row (first (filter #(= "row" (:value %)) (sp/query-entities storage :input-binding {:fn-id fid})))
          command {:fn-id fid :binding-id (:id row) :value "row-b-apart"}
          preview (change/preview ctx :edit command)]
      (change/apply! ctx :edit (merge command (select-keys preview [:expected-state :expected-version]))))
    (let [parent (fn-id-by-name storage "str-replace")
          row (first (sp/query-entities storage :binding {:fn-id fid :slot-id (slot-id storage parent "match")}))]
      (entities/update-entity "binding" (:id row) {:value "row-b-apart" :value-present true} ctx))))


(defn- findings-naming
  [ctx fid suppress]
  (filterv #(some #{fid} (:fn-ids %)) (lg/lint-branch ctx suppress)))


(deftest duplicate-definition-through-storage-test
  (let [{:keys [ctx storage]} *graph*
        a (make-probe! ctx storage "lint-probe-a" "title")
        b (make-probe! ctx storage "lint-probe-b" "title")]
    (testing "two structurally identical user fn-defs are one duplicate-definition warning"
      (let [[f :as fs] (findings-naming ctx a #{})]
        (is (= 1 (count fs)))
        (is (= :duplicate-definition (:rule f)))
        ;; ids ride in :fns order (name-sorted), not uuid-sorted — the editor
        ;; zips the two
        (is (= [a b] (:fn-ids f)))
        ;; root-namespace rows carry the empty namespace in the live graph
        (is (= #{["" :lint-probe-a] ["" :lint-probe-b]} (set (:fns f))))))
    (testing "the per-ctx snapshot the lint reads agrees with a storage read"
      (is (= (into #{} (map :id) (:fns (types-api/cached-or-load-graph ctx)))
             (into #{} (map :id) (:fns (types-api/load-graph-entities-uncached storage))))))
    (testing "the platform's own fn-defs raise nothing (the corpus gate keeps them clean)"
      ;; Scoped to findings made only of package-owned rows: the graph is
      ;; shared across this namespace's deftests, so another test's probes
      ;; may be live here.
      (is (empty? (filter (fn [f] (every? owned/owned-fn-id? (:fn-ids f)))
                          (lg/lint-branch ctx #{})))))
    (testing "the entry the Lint panel stores hides the finding"
      (let [[f] (findings-naming ctx a #{})
            stored {:rule "duplicate-definition" :fn-ids (mapv str (:fn-ids f))}
            key [(keyword (:rule stored)) (vec (sort (:fn-ids stored)))]]
        (is (= (lint/finding-key f) key))
        (is (empty? (findings-naming ctx a #{key})))
        (testing "a third copy is a new key — the old suppression no longer applies"
          (let [c (make-probe! ctx storage "lint-probe-c" "title")
                [g] (findings-naming ctx a #{key})]
            (is (some? g))
            (is (= [a b c] (:fn-ids g)))))))))


(deftest unreferenced-private-through-storage-test
  (let [{:keys [ctx storage]} *graph*
        dead (make-probe! ctx storage "_lint-probe-dead" "other")]
    (testing "a user `_`-private nothing references is a warning"
      (let [[f] (findings-naming ctx dead #{})]
        (is (= :unreferenced-private (:rule f)))))
    (testing "referencing it from another fn clears the finding"
      (let [parent (fn-id-by-name storage "str-replace")
            user (:id (entities/create-entity "fn" {:name "lint-probe-user" :parent-ids [parent]} ctx))]
        (bind-field! ctx storage parent user "string" {:ref-fn-id dead})
        (is (empty? (filterv #(= :unreferenced-private (:rule %)) (findings-naming ctx dead #{}))))))))


(deftest branch-lint-warnings-display-rows-test
  ;; The display row is graph composition over `:branch-lint-findings`:
  ;; the wire shape the Lint tab and the problem lens read must not move.
  ;; The graph is shared across this namespace's deftests (random order),
  ;; so the probe pair is un-duplicated on the way out — otherwise
  ;; `duplicate-definition-through-storage-test`'s "the platform raises
  ;; nothing" check would see it.
  (let [{:keys [ctx storage all-name->id]} *graph*
        a (make-probe! ctx storage "lint-row-a" "row")
        b (make-probe! ctx storage "lint-row-b" "row")
        warnings #(installed/execute-with-named-args ctx (get all-name->id :branch-lint-warnings)
                                                     {:suppressed %})]
    (try
      (let [rows (warnings [])
            row (first (filter #(= [(str a) (str b)] (:fn-ids %)) rows))]
        (is (some? row) (pr-str rows))
        (is (= "duplicate-definition" (:rule row)))
        (is (string? (:message row)))
        (is (number? (:weight row)))
        (is (= (str a "," b) (:fn-ids-csv row)))
        (is (= [{:id (str a) :name "lint-row-a" :ns ""} {:id (str b) :name "lint-row-b" :ns ""}]
               (:fns row)))
        (testing "a stored suppression drops the row"
          (is (not-any? #(= [(str a) (str b)] (:fn-ids %))
                        (warnings [{:rule "duplicate-definition" :fn-ids [(str a) (str b)]}])))))
      (finally
        (change-pattern! ctx storage b)))
    (is (empty? (findings-naming ctx a #{})))))


(deftest namespace-rename-refreshes-finding-paths-test
  ;; Regression: a `:ns` write moves no graph row, so the snapshot kept its
  ;; identity and the lint memo kept answering with the OLD dotted path.
  (let [{:keys [ctx storage]} *graph*
        ns-row (entities/create-entity "ns" {:name "lintnsold"} ctx)
        a (make-probe! ctx storage "lint-ns-a" "ns-probe")
        b (make-probe! ctx storage "lint-ns-b" "ns-probe")]
    (try
      (doseq [fid [a b]]
        (entities/update-entity "fn" fid {:namespace-id (:id ns-row)} ctx))
      (is (= #{["lintnsold" :lint-ns-a] ["lintnsold" :lint-ns-b]}
             (set (:fns (first (findings-naming ctx a #{}))))))
      (entities/update-entity "ns" (:id ns-row) {:name "lintnsnew"} ctx)
      (is (= #{["lintnsnew" :lint-ns-a] ["lintnsnew" :lint-ns-b]}
             (set (:fns (first (findings-naming ctx a #{}))))))
      (finally
        ;; The pair is a live duplicate; the other tests here assert the
        ;; branch raises nothing beyond their own probes (random order).
        (doseq [fid [a b]] (entities/delete-entity "fn" fid ctx))))
    (is (empty? (findings-naming ctx a #{})) "the probes leave no finding behind")))


(deftest branch-lint-findings-normalization-test
  (let [{:keys [ctx all-name->id]} *graph*
        a (random-uuid)
        b (random-uuid)
        captured (atom nil)
        raw {:rule :duplicate-definition :message "same shape" :weight 4
             :fn-ids [b a]
             :fns [[nil :second] ["tools" :first]]}
        run #(installed/execute-with-named-args ctx (get all-name->id :branch-lint-findings)
                                                {:suppressed %})]
    (with-redefs [lg/lint-branch (fn [_ suppress]
                                   (reset! captured suppress)
                                   [raw])]
      (is (= [{:rule "duplicate-definition" :message "same shape" :weight 4
               :fn-ids [(str b) (str a)]
               :fns [{:id (str b) :name "second" :ns nil}
                     {:id (str a) :name "first" :ns "tools"}]}]
             (run [{:rule "duplicate-definition" :fn-ids [(str b) (str a)]}])))
      (is (= [[:duplicate-definition (vec (sort [(str a) (str b)]))]] @captured))
      (testing "empty suppression input and empty findings stay empty"
        (with-redefs [lg/lint-branch (fn [_ suppress]
                                       (reset! captured suppress)
                                       [])]
          (is (= [] (run [])))
          (is (= [] @captured))))
      (testing "member pairing stops at the shorter input"
        (with-redefs [lg/lint-branch (fn [_ _] [(assoc raw :fns [[nil :second]])])]
          (is (= [{:id (str b) :name "second" :ns nil}]
                 (:fns (first (run []))))))))))
