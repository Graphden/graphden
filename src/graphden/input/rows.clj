(ns graphden.input.rows
  "Validated persisted addresses and expressions for offline structured inputs."
  (:require
    [clojure.string :as str]
    [graphden.input.core :as input]))


(defn- reject!
  [code]
  (throw (ex-info "Invalid structured input storage row"
                  {:type :input/invalid-row :code code})))


(defn uuid-path
  "JSONB may decode UUIDs as strings. Normalize before identity comparison."
  [path]
  (when-not (and (vector? path) (<= (count path) 128))
    (reject! :invalid-path))
  (mapv (fn [id]
          (cond
            (uuid? id) id
            (string? id) (or (parse-uuid id) (reject! :invalid-path))
            :else (reject! :invalid-path))) path))


(defn default-source?
  "A metadata row may name an address to read when the input is absent."
  [{:keys [expression-kind projection-path projection-scope-path]}]
  (and (nil? expression-kind) (or (some? projection-path) (some? projection-scope-path))))


(defn public-name?
  "An authored input label names one field at its existing address."
  [value]
  (and (string? value) (<= 1 (count value) 128)
       (not-any? #(or (Character/isWhitespace ^char %) (= \: %)) value)
       (simple-keyword? (keyword value))))


(defn- public-source?
  "A nested capture can relay the same field from the root. When a
   projection is rebased, its original owner distinguishes it from a loop."
  [{:keys [projection-scope-path scope-path origin-fn-id fn-id target-path projection-path]}]
  (or (seq projection-scope-path)
      (and (= [] projection-scope-path) (= target-path (uuid-path projection-path))
           (or (seq scope-path) (and (uuid? origin-fn-id) (not= origin-fn-id fn-id))))))


(defn normalize
  [row]
  (when-not (and (uuid? (:id row)) (uuid? (:fn-id row)))
    (reject! :invalid-owner))
  (let [kind (:expression-kind row)
        default? (default-source? row)
        row (-> row
                (update :scope-path uuid-path)
                (update :target-path uuid-path))]
    (when (and (some? (:public-root row))
               (not (and (true? (:public-root row))
                         (or (some? (:public-name row))
                             (and (= "projection" kind)
                                  (public-source? row)
                                  (= 1 (count (uuid-path (:projection-path row))))
                                  (not-any? some? (map row [:description :required :terminal :type-override-fn-id]))))
                         (= 1 (count (:target-path row))))))
      (reject! :invalid-public-root))
    (when (some? (:public-name row))
      (when-not (and (public-name? (:public-name row)) (seq (:target-path row))
                     (not (:value-present row))
                     (not-any? some? (map row [:expression-kind :value :ref-fn-id :resolver-fn-id
                                               :projection-path :projection-scope-path :description
                                               :type-override-fn-id :required :terminal])))
        (reject! :invalid-public-name)))
    (when (or (and (not= "value" kind)
                   (or (some? (:value row)) (some? (:resolver-fn-id row))))
              (and (not= "projection" kind) (not default?)
                   (or (some? (:projection-path row)) (some? (:projection-scope-path row)))))
      (reject! :invalid-expression))
    (when-not (case kind
                nil (and (not (:value-present row)) (nil? (:ref-fn-id row))
                         (or (not default?) (and (false? (:value-present row)) (vector? (:projection-path row))
                                                 (seq (:projection-path row)))))
                "value" (and (true? (:value-present row)) (nil? (:ref-fn-id row))
                             (or (nil? (:resolver-fn-id row)) (uuid? (:resolver-fn-id row))))
                "ref" (and (uuid? (:ref-fn-id row)) (not (:value-present row))
                           (nil? (:resolver-fn-id row)))
                "projection" (and (not (:value-present row)) (nil? (:ref-fn-id row))
                                  (nil? (:resolver-fn-id row)))
                false)
      (reject! :invalid-expression))
    (cond-> row
      (or default? (= "projection" kind))
      (-> (update :projection-scope-path uuid-path)
          (update :projection-path uuid-path)))))


(defn occupied?
  [row]
  (some? (:expression-kind row)))


(defn- normalized-state
  [rows]
  ;; Overlap and binding identity are local to one use. Comparing all
  ;; unrelated scopes while folding a large import makes the walk quadratic.
  (let [scopes (reduce
                 (fn [groups {:keys [fn-id scope-path target-path id] :as row}]
                   (if-not (occupied? row)
                     groups
                     (let [scope [fn-id scope-path]
                           entry {:binding-id id
                                  :expression (select-keys row [:expression-kind :value :value-present
                                                                :ref-fn-id :resolver-fn-id
                                                                :projection-scope-path :projection-path])}]
                       (assoc groups scope
                              (input/merge-bindings (get groups scope {}) {[scope target-path] entry})))))
                 {} rows)]
    (if (= 1 (count scopes))
      (first (vals scopes))
      (into {} cat (vals scopes)))))


(defn state
  "Build occupancy keyed by owner/use scope and field path. Metadata alone
   does not occupy a field. Reuse the stage-one overlap and origin laws."
  [rows]
  (normalized-state (map normalize rows)))


(defn check-inherited-occupancy!
  "Check already normalized rows in the receiving owner's scope. Metadata
   and a single occupied address cannot collide. The original owner and
   expression shape must have been validated before combining ancestors."
  [owner normalized]
  (let [occupied (filter occupied? normalized)]
    (when (next occupied)
      (normalized-state (map #(assoc % :fn-id owner) occupied))))
  nil)


(defn display-slot-id
  "Match a root field or nested input address to its layout anchor."
  [{:keys [fn-id target-path scope-path]}]
  (when (seq target-path)
    (if (or (seq scope-path) (next target-path))
      (let [key (str "input/" fn-id "/"
                     (when (seq scope-path) (str (str/join "/" scope-path) "/scope/"))
                     (str/join "/" target-path))]
        (java.util.UUID/nameUUIDFromBytes (String/.getBytes key java.nio.charset.StandardCharsets/UTF_8)))
      (first target-path))))
