(ns graphden.input.context
  "Immutable inputs to offline structured-input analysis. No storage reads or
   registry publication occur after construction. Names resolve at the caller."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]))


(defn reject!
  [code facts]
  (throw (ex-info "Structured input analysis could not resolve its contract"
                  (assoc facts :type :input/unresolved-contract :code code))))


(defn address-sort-key
  "Deterministic address ordering independent of ambient printer limits."
  [[scope path]]
  [(str (first scope)) (mapv str (second scope)) (mapv str path)])


(defn sort-addressed
  "Order by the full address key, including any tie breakers. Materialize
   the nested UUID strings once per entry instead of once per comparison."
  [key-fn entries]
  (if (next entries)
    (->> entries (map (juxt key-fn identity)) (sort-by first) (mapv second))
    (vec entries)))


(defn build-context
  "Accept branch-resolved maps (:fns/:fields/:members/:bindings), ID-keyed
   :type-bodies/:signatures and an already namespace-resolved :aliases map.
   A verified source may provide :source-field-types keyed by [field-id type-id]
   for generic field types erased by the legacy storage representation.
   :source-return-types uses [fn-id type-id] for erased generic, bottom and
   collection returns, including verified list builders. :source-binding-types retains
   exact source annotations and projection pins keyed by [binding-id type-id]. Named source declarations
   retain their authored form and available file path in :type-origins by UUID.
   :source-list-fragments retains verified generated-builder origins, including
   the source list-item IDs, positions and contributor scope.
   Missing aliases never fall back to the process registry. Marker policy is
   captured once unless explicitly supplied. :snapshot-id identifies this
   graph/type-policy snapshot for a caller-owned cache, not only the fn row.
   Stored absent/nil required is false. Native source adapters either emit an
   explicit boolean on every field or set :field-default-required? true;
   an explicitly stored nil remains false in either context."
  [snapshot]
  (let [context (merge {:fns {} :fields {} :members {} :bindings {}
                        :type-bodies {} :source-field-types {} :source-return-types {} :source-binding-types {} :type-origins {}
                        :source-list-fragments {} :signatures {} :aliases {} :alias-ids {}
                        :markers (shapes/markers-snapshot) :snapshot-id (random-uuid)
                        :field-default-required? false} snapshot)]
    (doseq [key [:fns :fields :members :bindings :type-bodies :source-field-types :source-return-types :source-binding-types :type-origins :source-list-fragments :signatures :aliases :alias-ids :markers]]
      (when-not (map? (get context key))
        (reject! :snapshot-map-required {:component key})))
    (when-not (boolean? (:field-default-required? context))
      (reject! :required-policy-required {}))
    (domains/with-index context)))


(defn call-with-types
  "Scope existing type primitives to this frozen snapshot. Fresh isolated
   atoms satisfy their registry API without permitting writes into the caller."
  [{:keys [aliases markers]} f]
  (binding [types/*type-aliases-override* (atom aliases)
            types/*alias-view* aliases
            shapes/*marker-registry-override* (atom markers)]
    (types/call-with-union-cache f)))
