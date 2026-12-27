(ns graphden.input.pinned-list-runtime
  "Prepare generated implementations from a verified package receipt. Executable
   code comes from the list compiler and the independently registered native."
  (:require
    [graphden.input.list-execution :as lists]
    [graphden.input.pinned-declarations :as declarations]
    [graphden.packages.native-abi :as native-abi]))


(defn implementations
  [{:keys [generated list-type-id]}]
  (update-vals generated
               (fn [{:keys [contract list-implementation input-type-id declaration-records]}]
                 {:input-id input-type-id :return-id list-type-id
                  :ordered-fields (mapv (juxt :id :name :required) (:fields contract))
                  :memberships (into #{} (comp (filter #(= :fn-slot (:kind %))) (map (juxt :id :slot-id :position))) declaration-records)
                  :signature (let [signature (:root-entry list-implementation)]
                               (get (native-abi/with-physical-abis {(:fn-id signature) signature} declaration-records)
                                    (:fn-id signature)))
                  :impl (lists/compile-arguments (get-in list-implementation [:generated-list :operands]))})))


(defn checked-declarations
  [list-module root signature impl]
  (let [trusted (assoc (implementations list-module) root {:signature signature :impl impl})]
    (declarations/verify! (:records list-module) (:definitions list-module) root trusted)
    (filterv #(not= :input-binding (:kind %)) (:records list-module))))
