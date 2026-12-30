(ns ^:serial graphden.crud.view-members-graph-test
  "Graph predicates over canonical concealed view facts, with native parity."
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.entities :as entities]
    [graphden.crud.entities.list :as entity-list]
    [graphden.crud.entities.views :as views]
    [graphden.executor.context :as context]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.exec-harness :as harness]))


(use-fixtures :once (harness/exec-fixture (str (ns-name *ns*))))


(defn- cohort
  [rows namespaces definitions effects problems run]
  (let [env {:base {:fns rows :slots [] :fn-slots [] :input-bindings []}
             :roled-fns (delay rows) :namespaces (delay namespaces)
             :rev-index (delay {:as-parent (frequencies (mapcat :parent-ids rows))})}
        rich registry/rich-type-of-id
        query sp/query-entities
        ids (set (map :id rows))]
    (with-redefs [entity-list/filter-env (constantly env)
                  registry/rich-type-of-id
                  (fn
                    ([id] (if (ids id) {:effects (get effects id #{})} (rich id)))
                    ([id arg] (get-in (if (ids id) {:effects (get effects id #{})} (rich id)) [:args arg])))
                  sp/query-entities
                  (fn [storage entity where & options]
                    (if (= entity :service)
                      (mapv (fn [id] {:fn-id id}) (:services problems))
                      (apply query storage entity where options)))
                  tenancy/tenant-app-routes
                  (fn [_] (mapv (fn [id] {:handler-fn-id id}) (:apps problems)))]
      (with-redefs-fn
        {#'views/decoded-view-facts (constantly definitions)
         #'views/problem-members (fn [& _]
                                   {:failed (delay (set (:failed problems)))
                                    :lint (delay (set (:lint problems)))})}
        #(run env)))))


(deftest every-axis-and-reference-intersection-match-the-native-contract
  (let [[a b c d e anon unnamed n-app n-tools n-tests n-utils v-db v-tools v-empty v-cycle-a v-cycle-b v-unsupported v-unnamed missing]
        (repeatedly 19 random-uuid)
        rows [{:id a :name "alpha" :namespace-id n-app :role :fn :parent-ids []}
              {:id b :name "beta" :namespace-id n-tools :role :fn :parent-ids [a] :type-error-count 2}
              {:id c :name "gamma" :namespace-id n-tests :role :fn :parent-ids [b]}
              {:id d :name "Record" :namespace-id n-app :role :record :parent-ids []}
              {:id e :name "application" :namespace-id n-utils :role :fn :parent-ids []}
              {:id anon :name "_anon-user-defined" :namespace-id n-app :role :fn :parent-ids [a]}
              {:id unnamed :name nil :namespace-id n-app :role :fn :parent-ids []}]
        namespaces [{:id n-app :name "app"} {:id n-tools :name "tools" :parent-id n-app}
                    {:id n-tests :name "tests" :parent-id n-app} {:id n-utils :name "apputils"}]
        definitions [{:id v-db :name "db" :filters {:effects ["db"]}}
                     {:id v-tools :name "tools" :filters {:namespaces ["app/tools"] :views [v-db]}}
                     {:id v-empty :name "empty" :filters {}}
                     {:id v-cycle-a :name "cycle-a" :filters {:views [v-cycle-b]}}
                     {:id v-cycle-b :name "cycle-b" :filters {:effects ["io"] :views [v-cycle-a]}}
                     {:id v-unsupported :name "unsupported" :filters {:effects ["db"]} :unsupported true}
                     {:id v-unnamed :name nil :filters {:effects ["db"]}}]
        effects {a #{:db :app/db} b #{:db :io} c #{:db} e #{:io} anon #{:db} unnamed #{:db}}
        problems {:failed [c] :lint [b] :services [b] :apps [c]}
        select-members (harness/prepare-stock "view-members")
        cases [{} {:name "  "} {:name "TOOLS.BE"} {:name "alpha"}
               {:effects ["db"]} {:effects ["app/db"]} {:effects [:app/db]}
               {:effects ["app/db" "db"]} {:effects [:db :io]} {:effects "db"}
               {:effects [nil false "db" ":io"]} {:effects ["unknown"]}
               {:uses [a]} {:uses [a b]} {:uses [(str a) "bad" nil a]} {:uses (str a)}
               {:namespaces ["app"]} {:namespaces " app "} {:namespaces ["APP/TOOLS"]}
               {:namespaces ["app"] :exclude ["app/tools"]}
               {:kinds ["types" "services"]} {:kinds ["fn"]} {:kinds ["apps"]}
               {:kinds ["tests"]} {:kinds ["secrets"]} {:kinds ["unknown"]}
               {:problems ["failed" "type-errors"]} {:problems ["lint"]}
               {:unused true} {:unused 0}
               {:uses [a] :effects ["db"] :kinds ["tests"] :namespaces ["app"]}
               {:uses [missing]} {:uses [a missing]}
               {:views [v-db v-tools]} {:views (str v-db)} {:views [v-empty]}
               {:views [v-cycle-a]} {:views [v-unsupported]} {:views [v-unnamed]} {:views [missing]}]]
    (cohort rows namespaces definitions effects problems
            (fn [_]
              (doseq [filters cases]
                (let [typed? (:stock-source harness/*context*)
                      normalized (cond-> filters
                                   (and typed? (string? (:effects filters))) (update :effects vector)
                                   (and typed? (string? (:namespaces filters))) (update :namespaces vector)
                                   (and typed? (string? (:uses filters))) (update :uses #(vector (parse-uuid %)))
                                   (and typed? (string? (:views filters))) (update :views #(vector (parse-uuid %)))
                                   (and typed? (contains? filters :unused)) (update :unused boolean))]
                  (when (not= filters normalized)
                    (is (= :execution-error/type-mismatch
                           (try (select-members filters) nil
                                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                        (pr-str filters)))
                  (is (= (views/view-members harness/*context* filters)
                         (select-members normalized))
                      (pr-str filters))))
              (let [seen (atom nil)]
                (views/project-view-cohort harness/*context* {:uses [a b]}
                                           (fn [facts]
                                             (reset! seen (:rows facts))
                                             {:ids [] :total 0 :truncated? false}))
                (is (= [c] (mapv :id @seen)) "Only matching users enter the selector, including transitive users"))
              (is (= [b c anon] (mapv :id (:fns (select-members {:uses [a]})))))
              (is (= [b] (mapv :id (:fns (select-members {:views [v-tools]})))))
              (is (= [c d e anon] (mapv :id (:fns (select-members {:unused true})))))))))


(deftest graph-selector-intersects-before-the-final-cap
  (let [select-members (harness/prepare-stock "view-members")
        ids (vec (repeatedly 507 random-uuid))
        rows (mapv (fn [i id] {:id id :name (str "match-" i) :parent-ids [] :role :fn}) (range) ids)]
    (cohort rows [] [] {} {}
            (fn [_]
              (let [result (select-members {:name "match"})]
                (is (= 507 (:total result)))
                (is (true? (:truncated? result)))
                (is (= (subvec ids 0 500) (mapv :id (:fns result)))))
              (let [result (select-members {:name "match-506"})]
                (is (= [(last ids)] (mapv :id (:fns result))))
                (is (= 1 (:total result)))
                (is (false? (:truncated? result))))))))


(deftest view-membership-uses-declared-privacy-independent-of-spelling
  (let [hidden (random-uuid)
        visible (random-uuid)
        rows [{:id hidden :name "ordinary" :parent-ids [] :role :fn}
              {:id visible :name "_anon-authored" :parent-ids [] :role :fn}]
        ctx (assoc harness/*context* :base-fns (with-meta {} {::owned/private-fn-ids #{hidden}}))]
    (cohort rows [] [] {} {}
            (fn [_]
              (is (= [visible] (mapv :id (:fns (views/view-members ctx {:unused true})))))
              (views/project-view-cohort
                ctx (views/normalise-filters {:unused true})
                (fn [facts]
                  (is (= [visible] (mapv :id (:rows facts))))
                  (is (true? (get-in facts [:known-ids hidden])))
                  {:ids [visible] :total 1 :truncated? false}))))))


(deftest canonical-cohort-rejects-forged-or-over-budget-selection
  (let [id (random-uuid) hidden (random-uuid) descriptor (random-uuid)
        rows [{:id descriptor :name nil :parent-ids [] :role :type}
              {:id id :name "visible" :parent-ids [] :role :fn}]
        select-members (harness/prepare-stock "view-members")
        filters (views/normalise-filters {:name "visible"})]
    (cohort rows [] [] {} {}
            (fn [_]
              (doseq [selection [{:ids [hidden] :total 1 :truncated? false}
                                 {:ids [descriptor] :total 1 :truncated? false}
                                 {:ids [id id] :total 2 :truncated? false}
                                 {:ids (repeat 501 id) :total 501 :truncated? true}
                                 {:ids [id] :total 0 :truncated? false}]]
                (is (= :crud/invalid-graph-selection
                       (:type (ex-data (try (views/project-view-cohort harness/*context* filters (constantly selection))
                                            nil (catch clojure.lang.ExceptionInfo e e)))))))
              (let [snapshot (atom nil)
                    result (views/project-view-cohort
                             harness/*context* filters
                             (fn [facts]
                               (reset! snapshot facts)
                               {:ids [id] :total 1 :truncated? false}))]
                (is (= [id] (mapv :id (:fns result))))
                (is (= [id] (mapv :id (:rows @snapshot))))
                (is (true? (get-in @snapshot [:known-ids descriptor])))
                (is (= #{:id :name :namespace-path :effects :kinds :problems :used-targets :unused?}
                       (set (keys (first (:rows @snapshot))))))
                (is (not (contains? @snapshot :storage)))
                (is (nil? (:unused? (first (:rows @snapshot)))))
                (is (every? #(or (nil? %) (string? %) (keyword? %) (number? %) (boolean? %)
                                 (uuid? %) (coll? %))
                            (tree-seq coll? seq @snapshot)))
                (let [forged {:name "visible" :facts {:rows [{:id hidden :name "forged"}]}
                              :candidate {:id hidden :name "forged"}}]
                  (if (:stock-source harness/*context*)
                    (is (= :unknown-input-field
                           (try (select-members forged) nil
                                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
                    (is (= [id] (mapv :id (:fns (select-members forged))))))))))))


(deftest public-view-inputs-retain-their-owned-slot-identities
  (let [owner (harness/fn-id "view-members")
        fields #{"name" "views" "uses" "effects" "kinds" "problems" "namespaces" "exclude" "unused"}
        slots (sp/query-entities harness/*storage* :fn-slot {:fn-id owner})]
    (is (= (set (map #(ids/slot-id owner %) fields)) (set (map :slot-id slots))))))


(deftest public-view-members-conceals-real-hidden-composition
  (let [storage harness/*storage*
        [target hidden caller] (repeatedly 3 random-uuid)
        label (str "view-hidden-" (random-uuid))
        previous @entity-list/view-impl-filter]
    (try
      (doseq [row [{:id target :name (str label "-target") :parent-ids []}
                   {:id hidden :name (str label "-owner") :parent-ids [target]}
                   {:id caller :name (str label "-caller") :parent-ids [hidden]}]]
        (sp/create-entity storage :fn row))
      (context/invalidate-graph-cache! harness/*context* [target hidden caller])
      (let [select-members (harness/prepare-stock "view-members")]
        (reset! entity-list/view-impl-filter nil)
        (is (= #{hidden caller} (set (map :id (:fns (select-members {:uses [target]}))))))
        (reset! entity-list/view-impl-filter #(entities/strip-impl-of % #{hidden}))
        (is (= [] (:fns (select-members {:uses [target]}))))
        (is (= [caller] (mapv :id (:fns (select-members {:uses [hidden]})))))
        (is (= [] (:parent-ids (first (:fns (select-members {:name (str label "-owner")})))))))
      (finally (reset! entity-list/view-impl-filter previous)))))


(deftest public-reference-intersection-precedes-cap-on-real-saved-views
  (let [storage harness/*storage*
        root (ids/fn-id "app.views" :explorer-view)
        prefix (str "view-cap-" (random-uuid))
        ns-row (sp/create-entity storage :ns {:name prefix})
        rows (mapv (fn [n] {:id (random-uuid) :name (str prefix "-" (format "%04d" n)) :namespace-id (:id ns-row)}) (range 502))
        _ (sp/create-entities storage :fn rows)
        inner (setup/create-composed-fn! storage (str prefix "-inner") root)
        outer (setup/create-composed-fn! storage (str prefix "-outer") root)]
    (setup/bind-value! storage (:id inner) (ids/slot-id root :namespaces) [prefix])
    (setup/bind-value! storage (:id outer) (ids/slot-id root :also-all) [(:id inner)])
    (context/invalidate-graph-cache!
      harness/*context*
      (into [(:id inner) (:id outer)] (map :id rows)))
    (let [select-members (harness/prepare-stock "view-members")
          initial (select-members {:views [(:id outer)]})
          selected (set (map :id (:fns initial)))
          omitted (first (remove #(selected (:id %)) rows))
          narrowed (select-members {:views [(:id outer)] :name (:name omitted)})]
      (is (= 502 (:total initial)))
      (is (= 500 (count (:fns initial))))
      (is (true? (:truncated? initial)))
      (is (= [(:id omitted)] (mapv :id (:fns narrowed))))
      (is (= 1 (:total narrowed)))
      (is (false? (:truncated? narrowed))))))


(deftest direct-name-bounds-facts-without-hiding-dependency-identities
  (let [[ns-id matched other] (repeatedly 3 random-uuid)
        rows [{:id matched :name "Foo" :namespace-id ns-id :parent-ids [other]}
              {:id other :name "Foo" :parent-ids []}]
        filters (views/normalise-filters {:name "TOOLS.f" :uses [other]})]
    (cohort rows [{:id ns-id :name "tools"}] [] {} {}
            (fn [_]
              (views/project-view-cohort
                harness/*context* filters
                (fn [facts]
                  (is (= [matched] (mapv :id (:rows facts))))
                  (is (true? (get-in facts [:known-ids other])))
                  (is (true? (get-in facts [:rows 0 :used-targets other])))
                  {:ids [matched] :total 1 :truncated? false}))))))


(deftest unmatched-tags-do-not-expand-the-cohort-facts
  (let [[target user] (repeatedly 2 random-uuid)
        rows [{:id target :name "target" :parent-ids [] :role :fn}
              {:id user :name "user" :parent-ids [target] :role :fn :type-error-count 2}]
        filters (views/normalise-filters
                  {:uses (into [target] (repeatedly 256 random-uuid))
                   :problems (into [:type-errors] (map #(keyword (str "unknown-" %))) (range 256))})
        view-id (random-uuid)
        observed (atom nil)]
    (cohort rows [] [{:id view-id :name "nested" :filters filters}] {} {}
            (fn [_]
              (views/project-view-cohort harness/*context* filters
                                         (fn [facts]
                                           (is (empty? (:rows facts)) "No user satisfies all direct uses chips")
                                           {:ids [] :total 0 :truncated? false}))
              ;; Nested filters are combined by the graph. They still need
              ;; sparse facts for each row, even with many unmatched tags.
              (views/project-view-cohort harness/*context* {:views [view-id]}
                                         (fn [facts]
                                           (reset! observed (into {} (map (juxt :id identity)) (:rows facts)))
                                           {:ids [] :total 0 :truncated? false}))))
    (is (= {} (:used-targets (get @observed target))))
    (is (= {target true} (:used-targets (get @observed user))))
    (is (= {} (:problems (get @observed target))))
    (is (= {:type-errors true} (:problems (get @observed user))))))
