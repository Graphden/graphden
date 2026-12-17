(ns graphden.input.migration-fixture
  "Reconstruct pre-conversion native declarations for the offline migrator.
   Execution and registry tests load the actual packaged implementations."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]))


(defn- original-field
  [field]
  (if (and (map? field) (contains? field :default))
    (assoc (dissoc field :default) :value (:default field))
    field))


(defn original-module
  [resource]
  (let [source (edn/read-string (slurp (io/resource resource)))]
    (if (and (= 2 (:input-format source))
             (every? #(and (:input %) (not-any? (set (keys %)) [:bind :configure :parent :parents :args]))
                     (:fns source)))
      (-> source
          (dissoc :input-format)
          (update :fns (fn [defs]
                         (mapv #(assoc (dissoc % :input) :args (update-vals (:input %) original-field)) defs))))
      source)))
