(ns graphden.input.callback-map
  "Carry a dictionary only at an authenticated migrated callback occurrence."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.rows :as rows]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.reference :as reference]))


(def ^:private tag "graphden.input/callback-envelope/2")
(def ^:private domain [:map :any :any])
(def ^:private handler-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)])


(defn- canonical-id
  [text]
  (when (string? text)
    (let [id (parse-uuid text)]
      (when (= text (str id)) id))))


(defn declaration
  [binding owner carrier local-ids]
  [tag [[(str binding) (str owner) (str carrier) (mapv str (sort local-ids))]]])


(defn- receipt-entry
  [item]
  (when (and (vector? item) (= 4 (count item)) (vector? (peek item)))
    (let [[binding owner carrier local-ids] item
          ids (mapv canonical-id [binding owner carrier])
          locals (mapv canonical-id local-ids)]
      (when (and (every? some? ids) (seq locals) (every? some? locals)
                 (= (count locals) (count (set locals))))
        (conj ids (set locals))))))


(defn- entries
  [{:keys [constraint]}]
  (when (and (vector? constraint) (= 2 (count constraint)) (= tag (first constraint))
             (vector? (peek constraint)))
    (into [] (keep receipt-entry) (peek constraint))))


(defn references
  [row]
  (map #(nth % 2) (entries row)))


(defn- expected-dictionary?
  [expected]
  (and (types/fn-type? expected)
       (= #{:arg} (set (keys (types/fn-args expected))))))


(defn occurrence
  [ctx target [root uses] {:keys [binding-id expected-type address origin-fn-id] :as incoming} contract]
  (let [claims (entries (get-in ctx [:fns target]))
        row (some-> (get-in ctx [:bindings binding-id]) rows/normalize)
        use? (and (= :graph-callable (get-in incoming [:reference :mode]))
                  (expected-dictionary? (reference/expected-callable expected-type))
                  (= binding-id (peek uses))
                  (= "ref" (:expression-kind row))
                  (= target (:ref-fn-id row))
                  (= handler-path (:target-path row))
                  (= [root (pop uses)] (first address))
                  (= (:target-path row) (second address)))
        accepted (when use?
                   (filter (fn [[binding owner]]
                             (and (= binding-id binding) (= owner origin-fn-id (:fn-id row))))
                           claims))
        active (when (= 1 (count accepted)) (first accepted))
        excluded (into #{} (mapcat #(nth % 3)) (remove #{active} claims))]
    {:excluded excluded
     :contract (if-let [[_ _ carrier] active]
                 (let [{t :type [arg :as fields] :fields} (descriptor/resolve-descriptor ctx carrier)]
                   (when-not (and (= {:arg domain} t) (= 1 (count fields)) (= :arg (:name arg))
                                  (not (some #(= :arg (:name %)) (:fields contract))))
                     (context/reject! :invalid-callback-envelope {:fn-id target}))
                   (-> contract (update :fields conj arg) (assoc-in [:type :arg] domain)))
                 contract)}))


(defn parameters
  [ctx {:keys [binding-id target-fn-id]} original declarations expected]
  (let [row (some-> (get-in ctx [:bindings binding-id]) rows/normalize)
        {:keys [origin-field-id type kind]} (get declarations :arg)
        target (get-in ctx [:fns target-fn-id])]
    (when (and (expected-dictionary? expected) (= "ref" (:expression-kind row))
               (= target-fn-id (:ref-fn-id row)) (= domain type) (= :input-field kind)
               (vector? original) (< 1 (count original)) (every? simple-keyword? original)
               (some (fn [[binding owner carrier]]
                       (and (= binding-id binding) (= (:fn-id row) owner)
                            (some #(= origin-field-id (:slot-id %)) (get-in ctx [:members carrier]))))
                     (entries target)))
      original)))


(defn private-source-record
  "Resolve only the authorized selector's own projection into its envelope."
  [{:keys [fns bindings members fields]} {:keys [fn-id id projection-scope-path projection-path]}]
  (when (and (= [] projection-scope-path) (= 1 (count projection-path)))
    (let [[field] projection-path
          candidates (into #{}
                           (keep (fn [[binding owner carrier local-ids]]
                                   (let [row (some-> (get bindings binding) rows/normalize)
                                         [member & more] (get members carrier)]
                                     (when (and (local-ids id) (= fn-id (:ref-fn-id row))
                                                (= owner (:fn-id row)) (= "ref" (:expression-kind row))
                                                (= handler-path (:target-path row))
                                                (= field (:slot-id member)) (empty? more)
                                                (= "arg" (get-in fields [field :name])))
                                       carrier))))
                           (entries (get fns fn-id)))]
      (when (= 1 (count candidates)) (first candidates)))))
