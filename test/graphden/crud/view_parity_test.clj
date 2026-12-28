(ns ^:serial graphden.crud.view-parity-test
  "Real graph reads for saved-view compatibility, intersections and live axes.
   Serial because the installed Apps callback is shared with the addon."
  (:require
    [clojure.set :as set]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.entities :as entities]
    [graphden.crud.entities.views :as read-views]
    [graphden.executor.context :as context]
    [graphden.executor.interface :as exec]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.storage.protocol.core :as sp]
    [graphden.tenancy.context :as tenancy]
    [graphden.types.diagnostics :as diagnostics]
    [graphden.versioning.storage.core :as vs]))


(use-fixtures :once (setup/create-container-fixture) exec/with-isolated-rich-types)


(defn- view-base!
  [storage]
  (let [input (sp/create-entity storage :fn {:name "filter-fields"})
        template (random-uuid)
        base (binding [access/*package-input-types* {template (:id input)}]
               (sp/create-entity storage :fn {:id template :input-type-fn-id (:id input) :name "view-template"}))
        slots (into {} (map-indexed
                         (fn [position [arg type]]
                           (let [slot (setup/create-slot! storage (name arg) type)]
                             (setup/attach-slot! storage (:id input) (:id slot) position)
                             [arg (:id slot)]))
                         [[:name :text] [:uses :fn-ref] [:also :fn-ref]
                          [:uses-all :sequence] [:also-all :sequence]
                          [:namespaces :sequence] [:problems :sequence]]))]
    {:id (:id base) :slots slots}))


(defn- member-ids
  [ctx filters]
  (into #{} (map :id) (:fns (entities/view-members ctx filters))))


(deftest inherited-view-axes-use-the-nearest-definition
  (let [[root parent child a b label ref-field list-field] (repeatedly 8 random-uuid)
        literal (fn [id value] {:target-path [id] :expression-kind "value" :value value})
        bindings {parent [(literal label "parent") (literal list-field [a])]
                  child [(literal label "child") {:target-path [ref-field] :expression-kind "ref" :ref-fn-id b}]}
        indices {:template {:id root}
                 :fn-map {parent {:parent-ids [root]} child {:parent-ids [parent]}}
                 :axes {label :name ref-field :also list-field :also-all}
                 :read-inputs bindings}]
    (is (= {:name "parent" :also [a]} (:filters (read-views/decode-view indices parent))))
    (is (= {:name "child" :also [b a]} (:filters (read-views/decode-view indices child))))
    (let [conflict (update-in indices [:read-inputs child] conj (literal label "other"))]
      (is (= [:name] (:unsupported (read-views/decode-view conflict child)))))))


(deftest nested-view-intersection-happens-before-the-result-cap
  (let [storage (setup/create-test-storage)]
    (try
      (let [ns-row (sp/create-entity storage :ns {:name "cap-probe"})
            rows (mapv (fn [n]
                         {:id (random-uuid) :name (format "cap-member-%04d" n)
                          :namespace-id (:id ns-row)}) (range 502))
            _ (sp/create-entities storage :fn rows)
            {:keys [id slots]} (view-base! storage)
            view (setup/create-composed-fn! storage "cap-view" id)
            _ (setup/bind-value! storage (:id view) (:namespaces slots) ["cap-probe"])
            ctx (assoc (context/create-context {:storage storage}) :view-template-id id)
            initial (entities/view-members ctx {:views [(:id view)]})
            omitted (first (set/difference (set (map :id rows)) (set (map :id (:fns initial)))))
            label (:name (sp/read-entity storage :fn omitted))]
        (is (= 502 (:total initial)))
        (is (= 500 (count (:fns initial))))
        (is (true? (:truncated? initial)))
        (is (= #{omitted} (member-ids ctx {:views [(:id view)] :name label}))))
      (finally (sp/close storage)))))


(deftest missing-and-empty-views-cannot-broaden-other-clauses
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [id]} (view-base! storage)
            empty-view (setup/create-composed-fn! storage "empty-view" id)
            _ (setup/create-base-fn! storage "match-probe")
            ctx (assoc (context/create-context {:storage storage}) :view-template-id id)
            missing (random-uuid)]
        (is (= #{} (member-ids ctx {:name "match-probe" :views [(:id empty-view)]})))
        (let [answer (entities/view-members ctx {:name "match-probe" :views [missing]})]
          (is (= [] (:fns answer)))
          (is (= {:views [missing]} (:missing answer)))))
      (finally (sp/close storage)))))


(deftest reference-and-inherited-list-identities-decode-without-duplicates
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [id slots]} (view-base! storage)
            a (setup/create-base-fn! storage "view-target-a")
            b (setup/create-base-fn! storage "view-target-b")
            parent (setup/create-composed-fn! storage "parent-view" id)
            child (setup/create-composed-fn! storage "child-view" (:id parent))
            _ (setup/bind-ref! storage (:id parent) (:uses slots) (:id a))
            _ (setup/bind-value! storage (:id parent) (:uses-all slots) [(:id b) (:id a)])
            _ (setup/bind-value! storage (:id child) (:problems slots) ["type-errors" "failed"])
            ctx (assoc (context/create-context {:storage storage}) :view-template-id id)
            listed (into {} (map (juxt :id identity)) (entities/list-explorer-views ctx))]
        (is (= #{(:id a) (:id b)} (set (get-in listed [(:id child) :filters :uses]))))
        (is (= ["type-errors" "failed"] (get-in listed [(:id child) :filters :problems])))
        (is (nil? (:unsupported (get listed (:id child))))))
      (finally (sp/close storage)))))


(deftest kinds-and-problems-intersect-on-the-current-branch
  (binding [diagnostics/*diagnostics-override* (atom {})]
    (let [storage (setup/create-branch-versioned-test-storage)]
      (try
        (let [type-row (sp/create-entity storage :fn {:name "parity-type"})
              base (setup/create-base-fn! storage "parity-fn")
              branch (vs/current-branch-id storage)
              ctx (context/create-context {:storage storage})]
          (diagnostics/record! branch (:id base) [{:message "wrong fn"}])
          (diagnostics/record! (random-uuid) (:id type-row) [{:message "other branch"}])
          (is (= #{} (member-ids ctx {:name "parity-" :kinds ["types"] :problems ["type-errors"]})))
          (diagnostics/record! branch (:id type-row) [{:message "wrong type"}])
          (is (= #{(:id type-row)}
                 (member-ids ctx {:name "parity-" :kinds ["types"] :problems ["type-errors"]}))))
        (finally (sp/close storage))))))


(deftest apps-use-the-installed-org-reader-and-do-not-count-as-plain-fns
  (let [storage (setup/create-test-storage)
        saved-reader @tenancy/list-tenant-app-routes-fn]
    (try
      (let [app (setup/create-base-fn! storage "app-probe")
            plain (setup/create-base-fn! storage "plain-probe")
            seen (atom [])
            ctx (context/create-context {:storage storage})]
        (reset! tenancy/list-tenant-app-routes-fn nil)
        (is (= #{} (member-ids ctx {:kinds ["apps"]})))
        (reset! tenancy/list-tenant-app-routes-fn
                (fn [org]
                  (swap! seen conj org)
                  [{:handler-fn-id (:id app)} {:handler-fn-id (random-uuid)}]))
        (is (= #{(:id app)} (member-ids ctx {:kinds ["apps"]})))
        (is (= #{(:id plain)} (member-ids ctx {:kinds ["fn"]})))
        (is (= [tenancy/public-org tenancy/public-org] @seen)))
      (finally
        (reset! tenancy/list-tenant-app-routes-fn saved-reader)
        (sp/close storage)))))


(deftest computed-clauses-are-explicit-and-never-broaden-a-view
  (let [storage (setup/create-test-storage)]
    (try
      (let [{:keys [id slots]} (view-base! storage)
            computation (setup/create-base-fn! storage "computed-name")
            view (setup/create-composed-fn! storage "computed-view" id)
            _ (setup/bind-ref! storage (:id view) (:name slots) (:id computation))
            ctx (assoc (context/create-context {:storage storage}) :view-template-id id)
            listed (first (filter #(= (:id view) (:id %)) (entities/list-explorer-views ctx)))
            members (entities/view-members ctx {:views [(:id view)] :name "computed"})]
        (is (= [:name] (:unsupported listed)))
        (is (= [] (:fns members)))
        (is (= [(:id view)] (:unsupported-views members))))
      (finally (sp/close storage)))))
