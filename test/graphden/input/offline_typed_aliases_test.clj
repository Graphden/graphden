(ns graphden.input.offline-typed-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-typed-aliases :as aliases]))


(deftest direct-and-mounted-projections-keep-distinct-sources
  (let [[owner outer inner edge source field native] (repeatedly 7 random-uuid)
        row {:id (random-uuid) :fn-id owner :scope-path [edge] :target-path [native]
             :projection-scope-path [] :projection-path [source] :expression-kind "projection" :value-present false}
        moved (assoc row :target-path [field])
        enclosing (assoc moved :fn-id outer :scope-path [inner edge] :projection-scope-path [inner])
        idx {:by-id {inner {:ref-fn-id owner}}}
        classify #(#'aliases/caller-edit idx %1 field %2)]
    (is (= [:move [row moved]] (classify [row] row)))
    (is (= [:drop row] (classify [row moved] row)))
    (is (= [:drop enclosing] (classify [row enclosing] enclosing)))
    (is (nil? (classify [(assoc row :projection-path [(random-uuid)]) enclosing] enclosing)))
    (is (thrown? clojure.lang.ExceptionInfo (classify [] (assoc row :projection-scope-path [inner]))))
    (let [self (assoc row :projection-scope-path [edge] :projection-path [field])]
      (is (= [:drop self] (classify [self] self))))))


(deftest preserve-unrelated-errors
  (let [plan {:exceptions [{:code :cross-reference-input :id (random-uuid)}]}]
    (is (= plan (aliases/replay {:branch [{}]} plan {:graph {}} identity {})))))


(deftest sequence-constraint-stays-on-the-public-input-of-json-encoding
  (let [[field domain] (repeatedly 2 random-uuid)
        row {:id (random-uuid) :type-override-fn-id domain :value-present false}
        project #(#'aliases/project-local {:field field :sequence-json? %} row)]
    (is (= domain (:type-override-fn-id (project false))))
    (is (nil? (:type-override-fn-id (project true))))
    (is (= [(:id row) "projection" [] [field] false]
           (mapv (project true) [:id :expression-kind :projection-scope-path :projection-path :value-present])))))


(deftest local-type-port-needs-one-unchanged-installation
  (let [[owner root id version slot type-id] (repeatedly 6 random-uuid)
        row {:id id :fn-id owner :org-id nil :target-path [slot] :scope-path [] :type-override-fn-id type-id}
        stamp {:id version :branch-id root :fn-id owner :created-at #inst "2026-01-02"
               :binding-id id :slot-id slot :type-override-fn-id type-id}
        event (-> (merge (dissoc row :id :org-id) stamp)
                  (dissoc :slot-id :binding-id)
                  (assoc :input-binding-id id))
        ctx {:root root :versions {id [stamp]} :projected {id [event]}
             :parents #{} :mounted #{} :fixed (delay (fn [id at] (and (= id owner) (= at stamp))))}
        proof {:row row :callers #{}}
        check #(#'aliases/fixed-local? % proof)]
    (is (check ctx))
    (doseq [changed [(assoc ctx :parents #{owner})
                     (assoc ctx :mounted #{owner})
                     (assoc ctx :fixed (delay (constantly false)))
                     (update-in ctx [:versions id] conj stamp)
                     (update-in ctx [:projected id] conj event)
                     (assoc-in ctx [:projected id 0 :id] (random-uuid))
                     (assoc-in ctx [:projected id 0 :branch-id] (random-uuid))
                     (assoc-in ctx [:projected id 0 :created-at] #inst "2026-01-03")
                     (assoc-in ctx [:projected id 0 :type-override-fn-id] (random-uuid))
                     (assoc-in ctx [:projected id 0 :target-path] [(random-uuid)])]]
      (is (not (check changed))))
    (doseq [key [:move :drop :callers]]
      (is (not (#'aliases/fixed-local? ctx (assoc proof key [row])))))))


(deftest type-edits-preserve-each-constraint-and-stamp
  (let [[owner root id slot field a b] (repeatedly 7 random-uuid)
        row {:id id :fn-id owner :scope-path [] :target-path [slot] :type-override-fn-id a}
        first-event {:id (random-uuid) :branch-id root :fn-id owner :created-at #inst "2026-01-02"
                     :binding-id id :slot-id slot :type-override-fn-id a}
        edit (assoc first-event :id (random-uuid) :created-at #inst "2026-01-03" :type-override-fn-id b)
        project #(-> % (dissoc :slot-id :binding-id) (assoc :scope-path [] :target-path [slot] :input-binding-id id))
        versions (mapv project [edit first-event])
        ctx {:root root :versions {id [first-event edit]} :projected {id versions}}
        check #(#'aliases/declaration-events % row)
        plan {:additions {:input-binding [row] :input-binding-version versions}}
        installed (#'aliases/install plan {:row row :field field :type-edit (mapv :id (check ctx))})]
    (is (= [first-event edit] (check ctx)))
    (is (= (mapv #(assoc % :expression-kind "projection" :projection-scope-path [] :projection-path [field]) versions)
           (get-in installed [:additions :input-binding-version])))
    (doseq [[key value] [[:slot-id (random-uuid)] [:fn-id (random-uuid)] [:ref-fn-id (random-uuid)]
                         [:resolver-fn-id (random-uuid)] [:value-present true] [:list-append true]
                         [:branch-id (random-uuid)] [:id (:id first-event)] [:created-at (:created-at first-event)]
                         [:required true] [:deleted-at #inst "2026-01-04"]]]
      (is (nil? (check (assoc-in ctx [:versions id 1 key] value)))))
    (doseq [[key value] [[:type-override-fn-id a] [:id (random-uuid)] [:input-binding-id (random-uuid)]
                         [:expression-kind "value"] [:author-id (random-uuid)] [:scope-path [(random-uuid)]]]]
      (is (nil? (check (assoc-in ctx [:projected id 0 key] value)))))
    (is (nil? (check (update-in ctx [:projected id] pop))))))
