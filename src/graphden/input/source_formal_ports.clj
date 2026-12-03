(ns graphden.input.source-formal-ports
  "Offline evidence for original callback formals with no value readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.source-env-routes :as routes]))


(defn plan
  "Retain ignored original names as ordinary optional ports. Sparse incoming
   maps require no assumed presence: these names have no physical positional
   readers and independently have no named supplied readers. Live names must
   remain ordinary unchanged owner fields in the final surface replay."
  ([index incoming owner] (plan index incoming owner nil))
  ([index incoming owner before]
   (let [graph (:graph index)
         contexts (:contexts incoming)
         callbacks (filterv #(= :callback (:mode %)) contexts)
         allowed? (or (:complete? incoming) (= :sparse-callback-presence (:reason incoming)))
         accepted (:accepted (surface/surface-names owner graph))
         parameters (into #{} (mapcat :parameters) callbacks)]
     (when (and (:complete? index) allowed?
                (every? #(#{:value :callback} (:mode %)) contexts)
                (empty? (get-in graph [:fn-map owner :lambda-params]))
                (every? accepted parameters))
       (let [names (sort accepted)
             observed (into {} (map #(vector % (routes/supplied-reader-ownership graph owner %))) names)
             ignored (filterv (fn [name]
                                (and (empty? (:readers (observed name)))
                                     (every? #(not-any? #{name} (vals (:positional %))) callbacks))) names)]
         (when (every? (fn [name]
                         ;; A port with actual positional reads must remain live;
                         ;; zero named readers cannot justify deleting that ABI.
                         (or (some #{name} ignored) (seq (:readers (observed name))))) names)
           {:version 1 :owner owner :contexts contexts
            :live-formals (into #{} (remove (set ignored)) parameters)
            :ignored-formals
            (mapv (fn [name]
                    {:field name :type :any :required false :authored nil
                     :ignored-formal {:version 1 :owner owner :field name
                                      :named-readers (:readers (observed name))
                                      :named-reader-ids (:all-reader-ids (observed name))
                                      :sites (filterv #(some #{name} (:parameters %)) callbacks)}}) (remove #(= :input-field (get-in before [:public-input :routes [%] :kind])) ignored))}))))))


(defn retained?
  "Each live original formal retains its exact public field. Ignored ports
   have ordinary owner-local addresses and cannot be wired to body readers."
  [before after owner receipt readers]
  (let [old (get-in before [:public-input :routes])
        current (get-in after [:public-input :routes])
        ignored (:ignored-formals receipt)]
    (and (= owner (:owner receipt))
         (every? #(= (old [%]) (current [%])) (:live-formals receipt))
         (every? (fn [{:keys [field type]}]
                   (let [route (current [field])]
                     (and (= :input-field (:kind route)) (= type (:completion-type route))
                          (not-any? #(= [field] (:source-names %)) readers)))) ignored))))
