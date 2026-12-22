(ns graphden.packages.linked-runtime
  "Native ABI, public names and route scopes from a pinned, linked module set."
  (:require
    [graphden.input.ambient-method :as ambient]
    [graphden.input.method-defaults :as defaults]
    [graphden.input.stored-route-scopes :as route-scopes]
    [graphden.packages.owned :as owned]
    [graphden.packages.sync :as sync]))


(defn- installed-inputs
  "Expose installed native roots to the same authoring checks as declared primitives.
   Child creation still checks the live fields, signature, effects and permissions."
  [base-fns catalog]
  (let [signatures (::owned/native-signatures (meta base-fns))
        types (into (or (::owned/primitive-input-types (meta base-fns)) {})
                    (keep (fn [{:keys [id name input-type-fn-id return-type-fn-id parent-ids]}]
                            (when (and (uuid? input-type-fn-id) return-type-fn-id (empty? parent-ids)
                                       (get signatures id) (owned/owned-impl? id (get base-fns (keyword name))))
                              [id input-type-fn-id])))
                    (:fn catalog))]
    (vary-meta base-fns assoc ::owned/primitive-input-types types)))


(defn prepare!
  "Take identities only from the verified local layout. The remote bundle
   supplies live rows and cannot declare native ownership."
  [{:keys [structured-graph] :as packages}]
  (let [catalog {:fn (vals (:fns structured-graph)) :input-binding (vals (:bindings structured-graph))}
        prepared (sync/prepare-base-fns-from-packages! packages)]
    (owned/record-owned-ids! (map :id (:fn catalog)))
    (-> prepared
        (update :base-fns installed-inputs catalog)
        (update :base-fns vary-meta assoc ::defaults/switches (defaults/switches (:base-fn-defs packages)))
        (update :base-fns vary-meta assoc ::ambient/public-labels (ambient/public-labels (:input-binding catalog)))
        (update :base-fns vary-meta assoc ::route-scopes/fragments (route-scopes/installed-fragments structured-graph)))))
