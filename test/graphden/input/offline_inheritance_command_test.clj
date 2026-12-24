(ns graphden.input.offline-inheritance-command-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.offline-inheritance-command :as command]
    [graphden.input.offline-inheritance-presentation :as presentation]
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
        inline (random-uuid)
        [module parent edge] (repeatedly 3 random-uuid)
        row {:id parent :fn-id owner :expression-kind "ref" :scope-path [] :ref-fn-id inline}
        ctx {:fns {owner {:namespace-id module} command {:namespace-id module}
                   inline {:namespace-id module}}
             :bindings {parent row edge (assoc row :id edge :fn-id inline :ref-fn-id command)}}
        independent? (fn [graph] (#'program/independent? graph owner))]
    (with-redefs [owned/owned-fn-id? #{owner command}]
      (is (not (independent? ctx))))
    (with-redefs [owned/owned-fn-id? #{owner command inline}]
      (is (independent? ctx))
      (is (independent? (-> ctx (update :bindings dissoc parent) (assoc-in [:bindings edge :fn-id] owner))))
      (doseq [changed [(assoc-in ctx [:fns inline :namespace-id] (random-uuid))
                       (assoc-in ctx [:fns inline :org-id] (random-uuid))
                       (assoc-in ctx [:fns owner :namespace-id] (random-uuid))
                       (assoc-in ctx [:bindings parent :scope-path] [edge])
                       (assoc-in ctx [:bindings parent :projection-scope-path] [edge])]]
        (is (not (independent? changed))))
      (is (nil? (program/prepare-fragment ctx owner {} {} (fn [& _] (throw (AssertionError. "Missing boot proof")))))))))


(deftest installed-readers-follow-only-local-aliases
  (let [[edge child leaf sibling port argument] (repeatedly 6 random-uuid)
        row {:scope-path [leaf] :target-path [port] :expression-kind "projection"
             :projection-scope-path [] :projection-path [argument]}
        follow (fn [rows]
                 (#'command/installed-alias {:by-id {edge {:ref-fn-id child}} :bindings {child rows}}
                                            [[edge leaf] [port]]))]
    (is (= [[edge] [argument]] (follow [row])))
    (is (= [[edge leaf] [port]] (follow [(assoc row :projection-scope-path [sibling])])))
    (is (= [[edge leaf] [port]] (follow [(dissoc row :expression-kind)])))
    (is (thrown? clojure.lang.ExceptionInfo (follow [row row])))
    (is (thrown? clojure.lang.ExceptionInfo (follow [(assoc row :expression-kind "value")])))))


(deftest independently-installed-callbacks-require-the-entire-family
  (let [issues (mapv (fn [id] {:code :rename-projection-required :entity :fn :id id})
                     [@#'command/item @#'command/pair-value])
        ctx {:list-paths (delay {}) :target {:fns {}}}]
    (doseq [pending [issues (pop issues)]]
      (let [plan {:exceptions pending}]
        (is (identical? plan (command/replay-installed ctx plan {})))))))


(deftest command-readers-start-at-the-last-edge-in-the-same-revision
  (let [[branch change a b] (repeatedly 4 random-uuid)
        event {:id a :created-at (java.util.Date. 1) :change-id change :branch-id branch :change-revision 8}
        later (assoc event :id b :created-at (java.util.Date. 2))
        stamp (fn [versions]
                (#'command/reader-stamp {:root branch :projected {a [event] b versions}} [change 8] [b a]))]
    (is (= later (stamp [later])))
    (is (nil? (stamp [])))
    (is (nil? (stamp [later later])))
    (is (nil? (stamp [(assoc later :change-revision 9)])))
    (is (nil? (stamp [(assoc later :branch-id (random-uuid))])))))


(deftest json-command-reuses-only-the-proved-optional-request
  (let [parser (ids/fn-id "web.crud" :parse-json-body)
        owner (ids/fn-id "app.inheritance" :_inheritance-command)
        input (random-uuid)
        field (migration/derived-id :json-request-field parser)
        relay (fn [id]
                (#'command/request-relay {:fns {owner {:input-type-fn-id input}}
                                          :members {input [{:position 2}]}}
                                         owner {:ref-fn-id parser} id))]
    (is (nil? (relay (random-uuid))))
    (is (= {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position 3}
           (:member (relay field))))))


(deftest model-port-stops-at-the-nearest-unbound-presenter
  (let [[edge child nested leaf input] (repeatedly 5 random-uuid)
        model @#'presentation/model
        reader {:uses [edge nested] :fn-id @#'presentation/model-owner :slot-id model :callbacks []}
        index {:fields {model {:id model}} :members {input [{:slot-id model}]}
               :by-id {edge {:ref-fn-id child} nested {:ref-fn-id leaf}}
               :fns {child {:input-type-fn-id input} leaf {:input-type-fn-id input}}}
        select-port (fn [t site] (#'presentation/model-port t {} site))]
    (is (= [edge] (select-port index reader)))
    (is (= [edge nested] (select-port (assoc-in index [:bindings child] [{:scope-path [] :target-path [model]}]) reader)))
    (is (nil? (select-port index (assoc reader :callbacks [child]))))))


(deftest request-replay-waits-for-both-dependencies
  (let [owner (ids/fn-id "app.inheritance" :_inheritance-preview)
        parent (ids/fn-id "app.inheritance" :preview-inheritance)
        parser (ids/fn-id "app.inheritance" :_inheritance-command)
        ctx {:target {:fns {owner {:parent-ids [parent]}}}}]
    (with-redefs-fn {#'command/operation-frame (fn [_ entry] (vec entry))}
      (fn []
        (is (empty? (command/operation-frames ctx #{owner parent})))
        (is (empty? (command/operation-frames ctx #{owner parser})))
        (is (= [[owner parser]] (command/operation-frames ctx #{owner})))))))


(deftest preview-can-supply-its-own-request-without-opening-the-fragment
  (let [owner @#'program/preview
        edge @#'program/command-edge
        field (random-uuid)
        row {:id (random-uuid) :fn-id owner :expression-kind "projection"
             :scope-path [edge] :target-path [field] :projection-scope-path []
             :projection-path [@#'program/request-port]}
        writer {:id edge :fn-id owner :expression-kind "ref" :ref-fn-id @#'program/command
                :scope-path [] :target-path [@#'program/command-port]}
        ctx {:bindings {edge writer} :fields {field {:name "request"}}}
        internal? (fn [r] (#'program/internal-request? ctx r))]
    (is (internal? row))
    (is (internal? (assoc row :scope-path [(str edge)])))
    (doseq [changed [(assoc row :fn-id (random-uuid))
                     (assoc row :target-path [(random-uuid)])
                     (assoc row :scope-path [edge (random-uuid)])
                     (assoc row :projection-scope-path [edge])
                     (assoc row :projection-path [(random-uuid)])
                     (assoc row :expression-kind "value")]]
      (is (not (internal? changed))))
    (is (not (#'program/internal-request? (assoc-in ctx [:bindings edge :ref-fn-id] (random-uuid)) row)))))


(deftest detached-input-retains-only-the-terminal-request-projection
  (let [handler @#'program/handler
        [outer edge request input] (repeatedly 4 random-uuid)
        row {:fn-id handler :expression-kind "projection"
             :scope-path [outer edge] :projection-scope-path []
             :target-path [request] :projection-path [@#'program/request-port]}
        ctx {:bindings {edge {:ref-fn-id @#'program/preview}}
             :fields {request {:name "request"}}
             :members {input [{:slot-id request}]}
             :fns {handler {} @#'program/preview {:input-type-fn-id input}}}
        permitted? (fn [uses r] (#'program/handler-request? ctx uses r))]
    (with-redefs [owned/owned-fn-id? #{handler}]
      (is (permitted? #{edge} row))
      (is (not (permitted? #{outer edge} row)))
      (is (not (permitted? #{edge} (assoc row :fn-id (random-uuid)))))
      (is (not (permitted? #{edge} (assoc row :scope-path [edge outer]))))
      (is (not (permitted? #{edge} (assoc row :projection-scope-path [outer]))))
      (is (not (permitted? #{edge} (assoc row :target-path [request outer])))))
    (with-redefs [owned/owned-fn-id? (constantly false)]
      (is (not (permitted? #{edge} row))))))
