(ns graphden.editor.template-compiler
  "Compiler declarations for the fixed, shipped editor interfaces. These
   declarations are temporary inputs to the cohort parser, never packages.")


(defn- unsupported!
  []
  (throw (ex-info "Unsupported editor template expression"
                  {:type :browser-plan/unsupported :reason :invalid-configuration})))


(defn- operand
  [form]
  (when-not (and (vector? form) (= 2 (count form))) (unsupported!))
  (let [[op v] form]
    (case op
      :value {:value v}
      :ref (if (keyword? v) {:ref v} (unsupported!))
      :project (if (and (vector? v) (= 1 (count v)) (simple-keyword? (first v)))
                 {:as (first v)}
                 (unsupported!))
      (unsupported!))))


(defn- argument
  [form]
  (if (and (vector? form) (= :list-builder (first form)))
    (let [{:keys [tail items] :as builder} (second form)]
      (when-not (and (= 2 (count form)) (map? builder) (= #{:tail :items} (set (keys builder)))
                     (= :append-only tail) (vector? items))
        (unsupported!))
      {:append (mapv operand items)})
    (operand form)))


(defn interface
  "Compile a direct interface body. Inherited input descriptions belong to
   the parent and must not allocate fresh anonymous types in the cohort."
  [{:keys [bind input configure] :as definition}]
  (if-not (contains? definition :bind)
    definition
    (do
      (when-not (and (map? bind) (map? input) (not (contains? definition :args))
                     (every? #(and (simple-keyword? %) (contains? input %)) (keys bind))
                     (or (nil? configure) (map? configure)))
        (unsupported!))
      (let [args (update-vals bind argument)
            typed (reduce-kv
                    (fn [result path policy]
                      (when-not (and (vector? path) (= 1 (count path)) (contains? input (first path))
                                     (map? policy) (= #{:type} (set (keys policy))) (some? (:type policy)))
                        (unsupported!))
                      (let [field (first path)]
                        (assoc result field (merge (get result field {:as field}) policy))))
                    args configure)]
        (assoc (dissoc definition :bind :input :configure) :args typed)))))


(defn- getter
  [field helper]
  (let [{:keys [parent bind configure]} helper]
    (when-not (and (= :core.collections/get parent)
                   (= {:key [:value field] :coll [:project [:input]]} bind)
                   (= #{[:coll]} (set (keys configure)))
                   (qualified-keyword? (get-in configure [[:coll] :type])))
      (unsupported!))
    (select-keys (interface helper) [:parent :args])))


(defn- callback-aliases
  [bind path]
  (reduce-kv
    (fn [aliases field form]
      (when-not (and (vector? form) (= 2 (count form))) (unsupported!))
      (let [[op target] form]
        (cond
          (vector? field)
          (if (and (< 1 (count field)) (every? simple-keyword? field)
                   (= [:project [(peek field)]] form))
            aliases
            (unsupported!))

          (not (simple-keyword? field)) (unsupported!)

          (= :project op)
          (let [source (:as (operand form))]
            (when-not (and (= :ref (get-in bind [source 0])) (not (contains? aliases source)))
              (unsupported!))
            (assoc aliases source field))

          (and (= :ref op) (qualified-keyword? target) (= path (namespace target))) aliases
          :else (unsupported!))))
    {} bind))


(defn callback
  "Compile a shipped callback adapter. A projected input may point at a
   local getter shared by several paths. Only copy that typed getter, never
   the callback implementation or any unverified helper."
  [definition path helpers]
  (if-not (contains? definition :bind)
    definition
    (let [{:keys [bind configure]} definition]
      (when-not (and (map? bind) (not (contains? definition :args)) (empty? configure))
        (unsupported!))
      (let [aliases (callback-aliases bind path)
            args (into {} (for [[field [op ref]] bind :when (= :ref op)
                                :let [target (get aliases field field)]]
                            [target (getter target (helpers (keyword (name ref))))]))]
        (assoc (select-keys definition [:name :parent :lambda-params :description :return-type :expects-effects])
               :args args)))))
