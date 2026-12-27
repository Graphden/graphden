(ns graphden.input.source-original-callables
  "Check original callable execution in a private V1 type registry."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.renames :as renames]
    [graphden.executor.composition.deps :as dependencies]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.slot-resolution :as slots]
    [graphden.types.check :as check]
    [graphden.types.check.narrowing :as narrowing]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(defn- check-original
  [{:keys [defs-by-name name->id]} graph roots]
  (let [visible (distinct (vals defs-by-name))
        originals (filter #(and (contains? (:fn-map graph) (:fn-id %))
                                (not (contains? roots (:fn-id %)))) visible)
        definitions (vals (into {} (map (juxt :fn-id identity)) originals))
        names (into {} (filter (comp (set (keys roots)) val)) name->id)
        view (atom {:by-id roots :by-name names})]
    (when (every? #(= (:fn-id %) (ids/fn-id (:namespace %) (:name %))) definitions)
      (binding [registry/*rich-types-override* view
                registry/*per-org-rich-override* (atom {})
                types/*alias-view* nil
                types/*type-aliases-override* (atom {})
                shapes/*marker-registry-override* (atom (shapes/markers-snapshot))]
        ;; Use package sync's marker/alias registration against this private
        ;; view. These passes never publish or invoke a user declaration.
        ((requiring-resolve 'graphden.packages.sync/register-type-aliases!) visible)
        (let [sorted (mapv check/checker-view (dependencies/topological-sort definitions #(slots/fn-ref-arg? %1 %2 defs-by-name) name->id))]
          (binding [check/*ref-return-memo* (atom {})]
            (doseq [definition sorted]
              (try (check/check-fn-def! definition)
                   (catch clojure.lang.ExceptionInfo error
                     (when-not (= :types/check-failed (:type (ex-data error))) (throw error))))))
          (let [narrowings (narrowing/build-caller-narrowings sorted)
                overrides (narrowing/build-ref-return-overrides sorted)]
            (binding [check/*ref-return-memo* (atom {})]
              (doseq [definition sorted]
                (narrowing/check-fn-def-with-narrowings! definition narrowings overrides))))
          (select-keys (:by-id @view) (map :fn-id definitions)))))))


(defn original-signatures
  [prepared graph roots]
  (try (check-original prepared graph roots)
       (catch clojure.lang.ExceptionInfo _ nil)))


(defn capture-contracts
  "Use the authenticated V1 HOF read in its original physical slot. The V2
   graph's omitted inputs are not evidence of that callback's execution."
  [before certificates witness]
  (when witness
    (let [edges (into {} (map (juxt :from identity)) (mapcat :edges certificates))]
      (into {} (keep (fn [[from {:keys [binding-id target-fn-id origin-fn-id source-legacy-slot]}]]
                       (let [[[owner path] [slot]] from
                             caller (get-in before [:scopes path :fn-id])
                             plan (get-in before [:closures from])]
                         (when (and (= owner (:fn-id before)) plan)
                           (when-let [source (witness caller origin-fn-id (or source-legacy-slot slot) binding-id target-fn-id)]
                             (when (= (:parameters source) (:parameters plan)) [from source]))))))
            edges))))


(defn witness
  [prepared compiler roots]
  (let [signatures (delay (original-signatures prepared @compiler roots))]
    (memoize
      (fn [caller origin slot id target]
        (binding [registry/*rich-types-override* (atom {:by-id roots :by-name {}}) registry/*per-org-rich-override* (atom {})]
          (let [graph @compiler
                row (get-in graph [:binding-by-fn-slot [origin slot]])
                [operand & more] (filter #(= slot (:slot-id %)) (bindings/collect-bindings caller graph))]
            (when (and (= origin (:fn-id row)) (= id (:id row)) (= slot (:slot-id row) (:slot-id operand))
                       (= target (:ref-fn-id row) (:ref-id operand)) (= :ref (:kind operand)) (true? (:is-fn operand))
                       (not (:produces-callable? operand)) (empty? more))
              (when-let [source (get @signatures target)]
                (when (and (or (= :unknown (:execution source))
                               (and (set? (:execution source)) (every? types/execution-profiles (:execution source)))) (contains? source :effects)
                           (not (types/callable-signature (:return source))))
                  {:binding-id id :target target :source-slot slot
                   :parameters (mapv keyword (renames/hof-lambda-params target slot operand caller graph))
                   :effects (or (:call-time-effects source) (:effects source))
                   :execution (:execution source)})))))))))
