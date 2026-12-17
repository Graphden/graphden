(ns graphden.packages.structured-capture
  "Reconstruct a component's private writer and its exposed argument slots.
   The writer name is only a claim until a parent read proves its identity."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  []
  (throw (ex-info "Unverified component capture" {:type :input/installed-module :code :unverified-component-capture})))


(defn- writer-id
  [label]
  (when (simple-keyword? label)
    (some-> (re-matches #"\$lexical-([0-9a-f-]{36})" (name label)) second parse-uuid)))


(defn private-member?
  "A lexical writer belongs to the defining scope. Descendants can
   inherit its reads without redeclaring the private input."
  [graph {:keys [id slot-id]}]
  (when-let [writer (writer-id (keyword (get-in graph [:fields slot-id :name])))]
    (and (= id (migration/derived-id :lexical-member writer))
         (= slot-id (migration/derived-id :lexical-field writer)))))


(defn- forwards
  [{:keys [bind]}]
  (for [[label form] bind
        :when (and (simple-keyword? label) (vector? form) (= :project (first form)))
        :let [path (second form) private (when (vector? path) (first path))
              id (writer-id private) ref (get bind private)]
        :when (and id (= [private] path) (vector? ref) (= :ref (first ref)))]
    {:label label :private private :writer id :callee (second ref)}))


(defn references
  "Private writer targets supply the physical slots for exposed inputs."
  [definition]
  (map :callee (forwards definition)))


(defn prepare
  "A promoted input belongs to the parent. Its child binds it through a
   private slot, and only declares the arguments needed by the private call."
  [graph names owner parent source inherited]
  (let [[{:keys [label private writer callee]} & others] (forwards source)]
    (when writer
      (let [field (some #(when (= label (:name %)) %) (:fields inherited))
            input-id (:id (migration/input-type-record {:id owner}))
            slot (migration/derived-id :lexical-field writer)
            child (descriptor/resolve-contract graph (names callee))
            arguments (for [[path form] (:bind source)
                            :when (and (vector? path) (= private (first path)))]
                        (let [k (second path)
                              node (some #(when (= k (:name %)) %) (:fields child))]
                          (when-not (and node (= [private k] path) (= [:project [k]] form)) (reject!))
                          (:id node)))]
        (when-not (and field (empty? others) (seq arguments)
                       (= (ids/slot-id parent label) (:id field))
                       (= (name private) (str "$lexical-" writer))
                       (not (get-in graph [:fields slot])))
          (reject!))
        {:owner owner :parent parent :writer writer :label label :private private
         :field (:id field) :arguments (set arguments)
         :slot {:kind :slot :name (name private) :id slot :type-fn-id (:type-id field) :required false}
         :binding-ids {[slot] writer [(:id field)] (migration/derived-id :component-forward owner slot (:id field))}
         :members (mapv (fn [position field]
                          {:kind :fn-slot :fn-id input-id :slot-id field :position position
                           :id (if (= slot field) (migration/derived-id :lexical-member writer)
                                   (migration/derived-id :implicit-input-member owner field))})
                        (iterate inc (:position (some #(when (= (:id field) (:slot-id %)) %)
                                                      (get-in graph [:members (get-in graph [:fns parent :input-type-fn-id])]))))
                        (cons slot (sort arguments)))}))))


(defn origins
  "Prove the writer against an actual destination in the parent's
   reference chain before assigning any promoted reader IDs."
  [captures resolve-path definitions]
  (reduce
    (fn [index {:keys [owner parent label writer field arguments]}]
      (let [paths (for [[path form] (:bind (definitions parent))
                        :when (and (vector? path) (= [:project [label]] form))] path)]
        (when-not (and (not (contains? index [parent field]))
                       (some (fn [path] (= writer (ids/binding-id owner (resolve-path parent path)))) paths))
          (reject!))
        (reduce (fn [result field] (assoc result [owner field] writer))
                (assoc index [parent field] writer) arguments)))
    {} captures))
