(ns graphden.input.source-mapping
  (:require
    [graphden.input.migration :refer [derived-id]]
    [graphden.schema.graph.schema :as graph-schema]))


(defn identity-mapping
  "Shared identity mapping for legacy memberships and authored bindings."
  [memberships bindings]
  {:binding-origins (into {} (map (fn [b] [[[(:fn-id b) []] [(:slot-id b)]] (:id b)])) bindings)
   :input-types (into {} (map (fn [id] [(derived-id :input-type id) id])) (keys memberships))
   :memberships (into {} (mapcat (fn [[owner ms]]
                                   (map (fn [m]
                                          [(derived-id :membership owner (:id m))
                                           (select-keys m [:id :fn-id])]) ms)))
                      memberships)})


(defn binding-origin
  "Parser callback lookup. Scope is [owner-fn-id use-path], never a global name."
  [migration-plan scope path]
  (get-in migration-plan [:mapping :binding-origins [scope path]]))


(defn legacy-binding
  "Read projection, never a second writer. New partial paths cannot be
   represented by a legacy slot and fail explicitly instead of flattening."
  [row]
  (when-not (and (empty? (:scope-path row)) (= 1 (count (:target-path row)))
                 (contains? #{nil "value" "ref"} (:expression-kind row))
                 (nil? (:public-name row))
                 (nil? (:projection-scope-path row)) (nil? (:projection-path row)))
    (throw (ex-info "This v2 binding has no legacy projection"
                    {:type :input/no-legacy-projection})))
  (assoc (select-keys row (conj (set (keys graph-schema/binding-fields)) :id))
         :slot-id (first (:target-path row))))
