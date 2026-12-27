(ns graphden.input.source-callback-readers
  "Replay an original positional call against the checked V2 reader addresses."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.registry.core :as registry]
    [graphden.input.source-env-routes :as env]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.input.source-use-paths :as use-paths]
    [graphden.packages.records.ids :as ids]))


(defn- original-call
  [prepared roots owner id slot callback]
  (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}})
            registry/*per-org-rich-override* (atom {})]
    (let [graph (readers/owner-index prepared owner)
          row (lookups/closest-binding-for-slot owner slot graph)
          [edge & more] (filter #(= slot (:slot-id %)) (bindings/collect-bindings owner graph))]
      (when (and (= [owner slot id callback] ((juxt :fn-id :slot-id :id :ref-fn-id) row))
                 (= id (ids/binding-id owner slot)) (= :ref (:kind edge)) (= callback (:ref-id edge))
                 (empty? more) (true? (:is-fn edge)) (false? (:produces-callable? edge)))
        (try (env/unary-positional-readers graph owner edge)
             (catch clojure.lang.ExceptionInfo error
               (when-not (#{::env/unsupported :compile/ambiguous-lambda-params} (:type (ex-data error)))
                 (throw error))
               nil))))))


(defn- original-site
  [context graph owner binding-id {[[root path] [slot :as fields]] :target}]
  (when (and (= owner root) (= [slot] fields) (uuid? slot) (= binding-id (first path)))
    (when-let [uses (use-paths/original-value-uses context graph [owner path] 1)]
      [(get-in graph [:scopes path :fn-id]) uses slot])))


(defn correspondence
  "One direct callback cell already receives the argument. Match it and
   every further original positional read by callee, original use path and
   field UUID. A separate nested graph callback starts another invocation."
  [prepared roots context graph {:keys [fn-id ref-fn-id id scope-path target-path expression-kind] :as row}]
  (let [[slot] target-path
        address [[fn-id []] target-path]
        {:keys [parameters call-sites external-captures]} (get-in graph [:closures address])
        [primary] call-sites
        call (get-in graph [:scopes [] :bindings address])]
    (when (and (= :checked (:status graph)) (= fn-id (:fn-id graph))
               (= "ref" expression-kind) (= [] scope-path) (= [slot] target-path)
               (= row (get-in context [:bindings id])) (= id (:binding-id call))
               (= {:kind :ref :fn-id ref-fn-id} (:expression call)) (= :graph-callable (get-in call [:reference :mode]))
               (= 1 (count parameters) (count call-sites)) (= parameters [(:parameter primary)])
               (empty? (:value-path primary)) (some? (original-site context graph fn-id id primary)))
      (when-let [{:keys [parameter readers]} (original-call prepared roots fn-id id slot ref-fn-id)]
        (let [sites (into [primary] external-captures)
              matches (group-by (partial original-site context graph fn-id id) sites)
              expected (set (map (juxt :fn-id :uses :slot-id) readers))
              matched (mapcat matches expected)
              targets (set (map :target matched))]
          (when (and (= parameters [parameter]) (every? #(empty? (:callbacks %)) readers)
                     (> (count expected) 1) (= (count readers) (count expected) (count targets))
                     (every? #(= 1 (count (matches %))) expected)
                     (targets (:target primary)))
            {:parameter parameter :parameters parameters :primary primary :targets targets :witness readers}))))))
