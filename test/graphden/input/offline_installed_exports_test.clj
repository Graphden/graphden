(ns graphden.input.offline-installed-exports-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-installed-exports :as exports]
    [graphden.packages.records.ids :as ids]))


(deftest wait-for-the-list-items-in-the-installation
  (let [[root change edge a b] (repeatedly 5 random-uuid)
        entry (ids/fn-id "app.registry" :_export-stripped-entry)
        stamp {:id (random-uuid) :branch-id root :change-id change :change-revision 8 :created-at #inst "2026-03-01"}
        event (assoc stamp :id (random-uuid) :created-at #inst "2026-03-02")
        ctx {:graph {:bindings-by-fn {entry [{:id edge}]} :items-by-binding {edge [{:id a} {:id b}]}}
             :root root :histories {:item {a [event] b [(assoc event :id (random-uuid))]}}}]
    (is (= (:created-at event) (:created-at (#'exports/installation ctx [stamp stamp]))))
    (is (nil? (#'exports/installation ctx [stamp nil])))
    (doseq [[k v] [[:branch-id (random-uuid)] [:change-id (random-uuid)] [:created-at #inst "2026-03-03"]
                   [:deleted-at #inst "2026-03-04"]]]
      (is (nil? (#'exports/installation (assoc-in ctx [:histories :item a 0 k] v) [stamp stamp]))))))


(deftest replace-the-port-without-overwriting-the-old-writer
  (let [[root owner input slot field writer] (repeatedly 6 random-uuid)
        old {:id (random-uuid) :branch-id root :created-at #inst "2026-01-01"}
        stamp (assoc old :id (random-uuid) :created-at #inst "2026-02-01")
        member {:id slot :fn-id input :slot-id field :position 2}
        row {:id writer :fn-id owner :scope-path [] :target-path [field] :expression-kind "value"
             :value-present true :value []}
        ctx {:root root :target {:fns {owner {:input-type-fn-id input}} :by-id {writer row}}
             :member-events {slot [old]} :projected {writer [old]} :origins {[[owner []] [field]] writer}}
        move (#'exports/move-member ctx stamp owner member)
        version (:transition (#'exports/move-writer ctx stamp nil member row))
        new-field (get-in move [:members 0 :slot-id])]
    (is (= {:member member :stamp stamp} (:retirement move)))
    (is (= {:value nil} (get-in move [:members 0 :input-default])))
    (is (not= field new-field))
    (is (= [writer [new-field] [] (:created-at stamp)]
           ((juxt :input-binding-id :target-path :value :created-at) version)))
    (is (thrown? clojure.lang.ExceptionInfo (#'exports/move-member ctx old owner member)))
    (is (thrown? clojure.lang.ExceptionInfo
          (#'exports/move-writer (assoc-in ctx [:origins [[owner []] [new-field]]] (random-uuid))
                                 stamp nil member row)))))


(deftest bundle-call-requires-the-actual-callee-at-installation
  (let [[root owner edge field child] (repeatedly 5 random-uuid)
        prior {:id (random-uuid) :branch-id root :fn-id owner :binding-id edge :slot-id field
               :created-at #inst "2026-01-01" :ref-fn-id (random-uuid) :value-present false}
        current (assoc prior :id (random-uuid) :created-at #inst "2026-01-02" :ref-fn-id child)
        versions (mapv #(migration/path-binding {} % true) [prior current])
        ctx {:root root :histories {:binding {edge [prior current]}} :projected {edge versions}
             :target {:by-id {edge (assoc (last versions) :id edge)}}}
        proof #(#'exports/installed-call % {:created-at #inst "2026-01-03"} edge)]
    (is (proof ctx))
    (is (not (proof (assoc-in ctx [:projected edge] [(last versions)]))))
    (is (not (#'exports/installed-call ctx prior edge)))
    (doseq [changed [(assoc-in ctx [:projected edge 0 :ref-fn-id] child)
                     (assoc-in ctx [:target :by-id edge :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:projected edge 1 :deleted-at] (:created-at current))
                     (assoc-in ctx [:histories :binding edge 1 :branch-id] (random-uuid))]]
      (is (not (proof changed))))))


(deftest namespace-alias-covers-every-inheriting-publisher
  (let [owner (ids/fn-id "app.registry" :export-namespace)
        [slot child input other first-copy second-copy] (repeatedly 6 random-uuid)
        member {:id (random-uuid) :fn-id owner :slot-id slot}
        field {:id slot :name "root" :source-slot-id (random-uuid)}
        fns {owner {:input-type-fn-id input} child {:parent-ids [owner] :input-type-fn-id other}}
        ctx {:graph {:fn-map fns :fn-slots-by-fn {owner [member]} :slot-map {slot field}}
             :target {:fns fns :fields {slot field}
                      :members {input [{:id first-copy :slot-id slot}] other [{:id second-copy :slot-id slot}]}}
             :memberships (zipmap [first-copy second-copy] (repeat (select-keys member [:id :fn-id])))}
        proof #(#'exports/namespace-alias % #{child} (constantly true))]
    (is (= (:id member) (proof ctx)))
    (is (nil? (#'exports/namespace-alias ctx #{child} (fn [_ id _] (= owner id)))))
    (doseq [changed [(assoc-in ctx [:graph :fn-map (random-uuid)] {:parent-ids [owner]})
                     (assoc-in ctx [:target :fns (random-uuid)] {:parent-ids [child]})
                     (assoc-in ctx [:target :fields slot :source-slot-id] (random-uuid))
                     (assoc-in ctx [:memberships second-copy :id] (random-uuid))]]
      (is (nil? (proof changed))))))
