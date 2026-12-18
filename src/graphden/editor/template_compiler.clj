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


(defn- lexical?
  [field]
  (and (simple-keyword? field) (re-matches #"\$lexical-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}" (name field))))


(defn- inline-reader
  [local field]
  (let [[op path :as form] (local field)
        source (when (vector? path) (first path))]
    (if (and (= :project op) (lexical? source))
      (do
        (when-not (and (= form [:project [source]]) (= :ref (get-in local [source 0])))
          (unsupported!))
        [field source])
      [field field])))


(defn- route
  "Classify compiler reads separately from the original scoped source.
   A lexical writer can feed multiple reads of one inherited field."
  [routes path form]
  (when-not (and (< 1 (count path)) (every? simple-keyword? path)
                 (vector? form) (= 2 (count form)))
    (unsupported!))
  (let [[op source] form
        target (peek path)]
    (cond
      (and (= :value op) (nil? source)) routes
      (not (and (= :project op) (vector? source))) (unsupported!)
      (= source [target]) routes
      (= source [(first path) target]) routes
      (and (= 1 (count source)) (lexical? (first source))
           (= target (get routes (first source) target)))
      (assoc routes (first source) target)
      :else (unsupported!))))


(defn- default-source
  [bind path policy]
  (let [[op source] (:default policy)]
    (when-not (and (= 2 (count path)) (every? simple-keyword? path)
                   (= :project op) (vector? source) (= 1 (count source))
                   (= policy {:default [:project source]})
                   (= :value (get-in bind [(first source) 0])))
      (unsupported!))
    (first source)))


(defn- component-argument
  [input arg]
  (if (= #{:append} (set (keys arg)))
    (mapv (fn [{:keys [as] :as item}]
            (let [t (get-in input [as :type])]
              (cond-> item (and as t (not= :any t)) (assoc :type t))))
          (:append arg))
    arg))


(defn component
  "Produce only the direct-call compiler view. The bundle retains the full
   definitions with scoped reads, defaults and public routes separately."
  [{:keys [bind input configure] :as definition}]
  (if-not (contains? definition :bind)
    definition
    (let [local (into {} (filter (comp keyword? key)) bind)
          scoped (remove (comp keyword? key) bind)
          routes (reduce (fn [m [path form]]
                           (when-not (vector? path) (unsupported!))
                           (route m path form)) {} scoped)
          defaults (into #{} (for [[path policy] configure :when (not= 1 (count path))]
                               (default-source local path policy)))
          readers (mapv (partial inline-reader local) (keys local))
          sources (into #{} (keep (fn [[field source]] (when (not= field source) source))) readers)
          calls (into {} (for [[field source] readers :when (not (or (sources field) (defaults field)))]
                           [field (local source)]))
          typed (into {} (filter #(= 1 (count (key %)))) configure)]
      (when-not (and (map? input) (every? #(contains? calls %) (keys routes))
                     (not-any? #(contains? calls %) (vals routes))
                     (= (count routes) (count (set (vals routes)))))
        (unsupported!))
      (let [fields (update-keys input #(get routes % %))
            compiled (interface (assoc definition :input fields
                                       :bind (update-keys calls #(get routes % %)) :configure typed))
            ;; The resolver walks the declared fields in order when multiple
            ;; references expose the same input. Binding maps are unordered.
            args (:args compiled)]
        (assoc compiled :args
               (into (array-map) (for [field (keys fields) :when (contains? args field)]
                                   [field (component-argument fields (args field))])))))))
