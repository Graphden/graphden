(ns graphden.input.offline-inheritance-command-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-inheritance-command :as command]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.stored-inheritance-program :as program]
    [graphden.input.stored-route-scopes :as partitions]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(deftest projections-are-rebased-through-their-own-reference-use
  (let [[parent edge child source slot] (repeatedly 5 random-uuid)
        row {:scope-path [edge] :target-path [slot] :expression-kind "projection"
             :projection-scope-path [] :projection-path [source]}
        target {:by-id {parent {:ref-fn-id child}} :bindings {child [row]}}
        at [[parent edge] [slot]]
        follow paths/alias-source]
    (is (= [[parent] [source]] (follow target at)))
    (is (= [[edge] [slot]] (follow target [[edge] [slot]])))
    (is (thrown? clojure.lang.ExceptionInfo (follow (assoc-in target [:bindings child 0 :expression-kind] "value") at)))
    (is (thrown? clojure.lang.ExceptionInfo (follow (assoc-in target [:bindings child] [(assoc row :projection-scope-path [edge] :projection-path [slot])])
                                                    at)))
    (is (thrown? clojure.lang.ExceptionInfo (follow (assoc-in target [:bindings child] [row row]) at)))))


(deftest parser-budget-is-bounded-by-the-number-of-authenticated-uses
  (let [owner (ids/fn-id "app.routes" :api-inheritance-preview)
        parser (ids/fn-id "app.inheritance" :_inheritance-wire-single)
        scope (random-uuid)
        row (fn [id] {:id id :fn-id owner :ref-fn-id parser :expression-kind "ref" :scope-path [(str scope)]})
        edges (repeatedly 7 random-uuid)
        ctx {:fns {parser {:lambda-params ["body"]}} :bindings (zipmap edges (map row edges))}
        additional (random-uuid)]
    (with-redefs [owned/owned-fn-id? #{owner parser}]
      (is (= (set (for [item edges] [scope item])) (partitions/partitions ctx owner)))
      (is (nil? (partitions/partitions (assoc-in ctx [:bindings additional] (row additional)) owner)))
      (is (nil? (partitions/partitions (assoc-in ctx [:fns parser :lambda-params] ["item"]) owner))))
    (with-redefs [owned/owned-fn-id? #{owner}]
      (is (nil? (partitions/partitions ctx owner))))))


(deftest intent-compilation-never-cuts-through-a-binding-or-projection
  (let [command (ids/fn-id "app.editor" :_inheritance-intent-command)
        preview (ids/fn-id "app.editor" :_inheritance-intent-preview)
        model (ids/fn-id "app.inheritance" :_preview-inheritance-model)
        route (ids/fn-id "app.routes" :partial-inheritance-intent)
        targets (concat (repeat 4 command) (repeat 7 preview))
        edges (repeatedly 11 random-uuid)
        rows (map (fn [id target] {:id id :expression-kind "ref" :scope-path [] :ref-fn-id target}) edges targets)
        ctx {:bindings (zipmap edges rows) :fns (zipmap [route command preview model] (repeat {}))}
        independent? (fn [view] (#'program/independent? view route))]
    (with-redefs [owned/owned-fn-id? (set (keys (:fns ctx)))]
      (is (independent? ctx))
      (doseq [path [:scope-path :projection-scope-path]]
        (is (not (independent? (assoc-in ctx [:bindings (last edges) path] [(str (first edges))])))))
      (is (not (independent? (assoc-in ctx [:fns model :parent-ids] [command]))))
      (is (not (independent? (assoc-in ctx [:fns preview :org-id] "other")))))))


(deftest uuid-item-inherits-the-parser-and-keeps-the-field-for-errors
  (let [[record value argument writer] (repeatedly 4 random-uuid)
        parent (ids/fn-id "app.inheritance" :_inheritance-wire-required-uuid)
        owner (ids/fn-id "app.inheritance" :_inheritance-wire-uuid-item)
        row {:id writer :ref-fn-id (ids/fn-id "app.inheritance" :_inheritance-wire-uuid)
             :scope-path [] :target-path [value]}
        idx {:fns {owner {:input-type-fn-id record}}
             :fields {value {:name "value"} argument {:name "item"}}
             :members {record [{:slot-id value} {:slot-id argument}]}
             :bindings {parent [row]}}
        graph {:binding-by-fn-slot {[parent value] row}}
        address [[owner []] [value]]
        a {:status :checked
           :scopes {[] {:bindings {address {:origin-fn-id parent :binding-id writer :reference {:mode :value}}}}}
           :public-input {:root {:fields [{:name :item :address [[owner []] [argument]]}
                                          {:name :wire-field :address [[owner []] [@#'command/field]]}]}}}
        valid? #(#'command/uuid-inputs? idx graph %)]
    (is (valid? a))
    (is (not (valid? (assoc-in a [:scopes [] :bindings address :binding-id] (random-uuid)))))
    (is (not (valid? (assoc-in a [:public-input :root :fields 0 :address] address))))
    (is (not (valid? (update-in a [:public-input :root :fields] pop))))))


(deftest standalone-parser-accepts-only-an-owned-independent-call
  (let [owner (ids/fn-id "app.editor" :fragment)
        command (ids/fn-id "app.editor" :_inheritance-intent-command)
        label "_anon-0123456789abcdef"
        inline (ids/fn-id "app.editor" (keyword label))
        [module parent edge] (repeatedly 3 random-uuid)
        row {:id parent :fn-id owner :expression-kind "ref" :scope-path [] :ref-fn-id inline}
        ctx {:fns {owner {:namespace-id module} command {:namespace-id module}
                   inline {:namespace-id module :name label}}
             :bindings {parent row edge (assoc row :id edge :fn-id inline :ref-fn-id command)}}
        independent? (fn [graph] (#'program/independent? graph owner))]
    (with-redefs [owned/owned-fn-id? #{owner command}]
      (is (independent? ctx))
      (is (independent? (-> ctx (update :bindings dissoc parent) (assoc-in [:bindings edge :fn-id] owner))))
      (doseq [changed [(update ctx :bindings dissoc parent)
                       (assoc-in ctx [:bindings (random-uuid)] (assoc row :id (random-uuid)))
                       (assoc-in ctx [:fns inline :name] "_anon-0123456789abcdee")
                       (assoc-in ctx [:fns inline :org-id] (random-uuid))
                       (assoc-in ctx [:fns owner :namespace-id] (random-uuid))
                       (assoc-in ctx [:bindings parent :scope-path] [edge])
                       (assoc-in ctx [:bindings parent :projection-scope-path] [edge])]]
        (is (not (independent? changed))))
      (is (nil? (program/prepare-fragment ctx owner {} {} (fn [& _] (throw (AssertionError. "Missing boot proof")))))))))
