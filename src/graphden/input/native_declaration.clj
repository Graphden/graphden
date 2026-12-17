(ns graphden.input.native-declaration
  "Shared input declaration checks for native implementations and offline analysis.")


(defn- native-field?
  [[key field]]
  (and (simple-keyword? key)
       (or (simple-keyword? field)
           (and (map? field) (some? (:type field))
                (every? #{:type :description :required :default} (keys field))
                (boolean? (get field :required true))
                (or (not (contains? field :default)) (contains? field :required))))))


(defn module?
  "Recognize native input declarations without granting permission to run code."
  [module]
  (and (= 2 (:input-format module))
       (string? (:namespace module))
       (every? #{:input-format :namespace :description :fns} (keys module))
       (vector? (:fns module)) (seq (:fns module))
       (= (count (:fns module)) (count (set (map :name (:fns module)))))
       (every? (fn [d]
                 (and (simple-keyword? (:name d))
                      (every? #{:name :description :input :return-type :tags :effects :expects-effects :branch-local?} (keys d))
                      (or (not (contains? d :expects-effects))
                          (and (set? (:expects-effects d))
                               (every? simple-keyword? (:expects-effects d))))
                      (:return-type d)
                      (map? (:input d))
                      (every? native-field? (:input d))))
               (:fns module))))


(defn abi-fields
  "Native implementations use :value for a field fallback. Preserve absent,
   nil and false. A field without a default is passed through unchanged."
  [definition]
  (if-let [fields (:input definition)]
    (update-vals fields (fn [field]
                          (if (and (map? field) (contains? field :default))
                            (assoc (dissoc field :default) :value (:default field))
                            field)))
    (:args definition)))


(defn migration-source
  "Offline only. Project native fields onto the original source ABI so the
   migration of a dependent module can resolve them. Never lower bindings."
  [module]
  (if (module? module)
    (-> module
        (dissoc :input-format)
        (update :fns (fn [defs]
                       (mapv #(assoc (dissoc % :input) :args (abi-fields %)) defs))))
    module))
