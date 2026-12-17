(ns graphden.packages.structured-capture
  "Reconstruct a component's private writer and its exposed argument slots.
   The writer name is only a claim until a parent read proves its identity."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.inheritance :as inheritance]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-shared :as shared]))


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


(defn lexical-routes
  "Find call sites that can prove the original local writer. A generated
   label alone cannot authorize an arbitrary binding ID."
  [definitions names {:keys [input bind] :as source}]
  (into {}
        (for [[path form] bind
              :when (and (vector? path) (< 1 (count path) 130)
                         (vector? form) (= :project (first form)) (vector? (second form)))
              :let [label (first (second form))]
              :when (and (writer-id label) (= [:project [label]] form) (contains? input label)
                         (#{:value :ref} (get-in bind [label 0])))]
          [path (shared/destination definitions names source path)])))


(defn- inherited-callee
  [graph parent [via _ :as path]]
  (when (= 2 (count path))
    (let [lineage (set (inheritance/declaration-order graph parent))
          field (some #(when (= via (:name %)) (:id %)) (:fields (descriptor/resolve-contract graph parent)))
          [ref & others] (for [r (vals (:bindings graph))
                               :when (and (lineage (:fn-id r)) (= [] (:scope-path r))
                                          (= [field] (:target-path r)) (= "ref" (:expression-kind r)))]
                           (:ref-fn-id r))]
      (when (empty? others) ref))))


(defn lexical-fields
  "Reconstruct private fields from the actual destination type. Verify
   the same writer again once the whole graph is linked."
  [graph owner parent {:keys [bind]} routes]
  (let [claims (for [[path direct] routes
                     :let [callee (or direct (inherited-callee graph parent path))]
                     :when callee
                     :let [label (get-in bind [path 1 0])
                           writer (writer-id label)
                           field (some #(when (= (peek path) (:name %)) %)
                                       (:fields (descriptor/resolve-contract graph callee)))]
                     :when (and field (= writer (ids/binding-id owner (:id field))))]
                 [label {:writer writer :target (:id field)
                         :slot {:kind :slot :name (name label) :id (migration/derived-id :lexical-field writer)
                                :required false :type-fn-id (:type-id field)}}])]
    (into (sorted-map) claims)))


(defn lexical-members
  [input-id start private]
  (map-indexed (fn [position {:keys [writer slot]}]
                 {:kind :fn-slot :id (migration/derived-id :lexical-member writer)
                  :fn-id input-id :slot-id (:id slot) :position (+ position start)})
               (sort-by :writer (vals private))))


(defn verify-lexical!
  [private routes]
  (doseq [[label {:keys [target]}] private]
    (when-not (some (fn [{:keys [source-names row]}]
                      (and (= [label] source-names) (= [target] (:target-path row)))) (vals routes))
      (reject!))))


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
