(ns graphden.input.declared-members
  "Derive physical input memberships for both editor and package declarations."
  (:require
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-capture :as capture]))


(defn- inherited-origin
  "Locate the ancestor that introduced the membership. Descendants copy
   that first identity even when several generations share the same slot."
  [dependencies base lineage {:keys [id fn-id slot-id] :as member}]
  (or (some (fn [ancestor]
              (let [original (ids/fn-slot-id ancestor slot-id)]
                (when (= id (migration/derived-id :membership base original)) original)))
            (concat lineage (keep #(get-in dependencies [:fns % :input-type-fn-id]) lineage)))
      (when (= id (ids/fn-slot-id fn-id slot-id)) id)
      (when-not (capture/private-member? dependencies member)
        (throw (ex-info "Cannot resolve inherited input membership" {:type :input/installed-module :code :unknown-derived-membership})))))


(defn derived-members
  [dependencies owner base inherited aliases]
  (let [lineage (inheritance/declaration-order dependencies base)
        extra (map-indexed (fn [position field] {:slot-id (:id field) :position position}) aliases)]
    (into [] (keep (fn [{:keys [slot-id] :as member}]
                     (let [origin (if (:id member)
                                    (inherited-origin dependencies base lineage member)
                                    (ids/fn-slot-id (:id owner) slot-id))
                           row (assoc (select-keys member [:slot-id :position :input-default]) :id origin)]
                       (when origin (assoc (migration/input-membership-record owner row) :kind :fn-slot)))))
          (concat inherited extra))))
