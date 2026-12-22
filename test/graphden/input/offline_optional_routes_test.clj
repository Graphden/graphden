(ns graphden.input.offline-optional-routes-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-optional-routes :as routes]
    [graphden.input.source-alias-shadow :as aliases]
    [graphden.packages.records.ids :as ids]))


(deftest optional-list-adapter-has-no-package-controlled-literal-or-call
  (let [[root edge receiver] (repeatedly 3 random-uuid)
        owner (ids/fn-id "app.registry" :semver-pick)
        field (ids/slot-id owner :versions)
        slot (ids/slot-id (ids/fn-id "app.registry" :_anon-9247da050c44fc74) :versions)
        event {:id (random-uuid) :branch-id root :input-binding-id edge :expression-kind "ref"
               :ref-fn-id receiver :created-at (java.util.Date. 4)}
        source {:id field :name "versions" :source-slot-id slot :required true
                :type-fn-id (ids/primitive-fn-id :sequence)}
        ctx {:root root :target {:by-id {edge {:ref-fn-id receiver}}
                                 :fields {field source slot {:id slot :name "versions"}}}
             :projected {edge [event]}}
        rows (aliases/empty-list-default-rows (partial #'routes/row owner) [edge] [slot] field)
        call (:id (first rows))
        build #(routes/adapters %1 owner %2)
        actual (build ctx (reverse rows))]
    (is (= rows (:routes actual)))
    (is (= (zipmap (map :id rows) (repeat event)) (:stamps actual)))
    (is (nil? (build ctx (assoc-in rows [0 :ref-fn-id] (random-uuid)))))
    (is (nil? (build ctx (assoc-in rows [2 :value] [42]))))
    (is (nil? (build ctx (conj rows (last rows)))))
    (is (nil? (build ctx (pop rows))))
    (is (nil? (build (assoc-in ctx [:projected edge] [event event]) rows)))
    (is (nil? (build (assoc-in ctx [:histories :binding call] [event]) rows)))
    (is (nil? (build (assoc-in ctx [:origins [[owner [edge]] [slot]]] call) rows)))
    (is (nil? (build (assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid)) rows)))
    (is (nil? (build (assoc-in ctx [:target :fields field :source-slot-id] (random-uuid)) rows)))))


(deftest shared-projection-requires-the-actual-change-of-its-member
  (let [[owner root field writer edge change] (repeatedly 6 random-uuid)
        member {:fn-slot-id (migration/derived-id :implicit-input-member owner field)
                :change-id change :change-revision 7 :created-at (java.util.Date. 5)}
        row {:id writer :target-path [field] :scope-path [edge]
             :projection-path [field] :projection-scope-path [] :expression-kind "projection"}
        event (assoc row :branch-id root :input-binding-id writer :id (random-uuid)
                     :change-id change :change-revision 7 :created-at (java.util.Date. 6))
        ctx {:root root :target {:bindings {owner [row]}} :projected {writer [event]}}
        check #(#'routes/shared-projection? % owner {:id field} member)]
    (is (check ctx))
    (is (not (check (assoc-in ctx [:projected writer 0 :change-id] (random-uuid)))))
    (is (not (check (assoc-in ctx [:projected writer 0 :created-at] (java.util.Date. 3)))))
    (is (not (check (assoc-in ctx [:target :bindings owner 0 :scope-path] []))))
    (is (not (check (assoc-in ctx [:projected writer 0 :branch-id] (random-uuid)))))))


(deftest lookup-default-recovers-only-the-exact-original-receiver
  (let [[root owner edge receiver] (repeatedly 4 random-uuid)
        parent (ids/fn-id "app.registry" :resolve-package-version)
        field (ids/slot-id (ids/fn-id "app.registry" :_anon-8776c103bf99015e) :pkg-name)
        slot (ids/slot-id (ids/fn-id "core.collections" :assoc) :value)
        event {:id (random-uuid) :branch-id root :input-binding-id edge :expression-kind "ref"
               :ref-fn-id receiver :created-at (java.util.Date. 4)}
        ctx {:root root :target {:by-id {edge {:ref-fn-id receiver}}
                                 :fields {field {:id field :name "pkg-name" :source-slot-id slot :required false
                                                 :type-fn-id (ids/primitive-fn-id :text)}}}
             :projected {edge [event]}}
        rows (aliases/optional-value-rows (partial #'routes/row parent) [edge] [field] field)
        trial {:fns {owner {:parent-ids [parent]}} :by-id (into {} (map (juxt :id identity)) rows)
               :bindings {parent rows}}
        leaf (select-keys (last rows) [:scope-path :target-path])
        check #(routes/inherited-reader ctx %1 {:fn-id owner :slot-id field} %2)]
    (is (= [{:scope-path [edge] :target-path [field]}] (check trial [leaf])))
    (is (nil? (check trial [leaf leaf])))
    (is (nil? (check trial [(assoc leaf :target-path [slot])])))
    (is (nil? (check (assoc-in trial [:bindings parent 1 :value] {:missing 42}) [leaf])))
    (is (nil? (check (update-in trial [:fns owner :parent-ids] conj receiver) [leaf])))))
