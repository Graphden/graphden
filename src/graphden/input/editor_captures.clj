(ns graphden.input.editor-captures
  "Addresses shared by composed editor calls. A captured field is declared
   once and linked from the input type of each caller that supplies it."
  (:require
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  []
  (throw (ex-info "Invalid editor input capture"
                  {:type :browser-plan/unsupported :reason :type-source-mismatch})))


(defn- native-field
  [installed parent field]
  (let [owner (get-in installed [:fns parent])]
    (when (and owner (empty? (:parent-ids owner))
               (some #(= field (:slot-id %)) (get-in installed [:members (:input-type-fn-id owner)])))
      (get-in installed [:slots field]))))


(defn resolve-receivers
  "A reference can be compiled with the callee's occupied field as its
   argument key. Rebind only when both native declarations prove the exact
   parser identities and the callee itself supplies the borrowed argument."
  [installed owners records]
  (let [bound (set (for [r records :when (= :binding (:kind r))] [(:fn-id r) (:slot-id r)]))]
    (mapv
      (fn [{:keys [kind fn-id slot-id ref-fn-id] :as edge}]
        (if (and (= :binding kind) ref-fn-id (bound [ref-fn-id slot-id]))
          (let [[parent :as parents] (:parent-ids (owners fn-id))
                [callee :as targets] (:parent-ids (owners ref-fn-id))
                field (native-field installed callee slot-id)
                label (some-> (:name field) keyword)
                target (when (and label parent) (ids/slot-id parent label))]
            (if (and target (not= slot-id target) (= parents [parent]) (= targets [callee])
                     (= slot-id (ids/slot-id callee label))
                     (= (:name field) (:name (native-field installed parent target))))
              (do
                (when (or (bound [fn-id target]) (not= (:id edge) (ids/binding-id fn-id slot-id))) (reject!))
                (assoc edge :slot-id target :id (ids/binding-id fn-id target)))
              edge))
          edge))
      records)))


(defn- member
  [owner slot position]
  (let [input (:input-type-fn-id owner)]
    (cond-> {:kind :fn-slot :fn-id input :slot-id slot :id (ids/fn-slot-id input slot) :position position}
      (:org-id owner) (assoc :org-id (:org-id owner)))))


(defn external-aliases
  "A wrapper may bind a nested alias from the authorized source graph.
   Already declared fields still use their inherited membership."
  [installed external parents owners records addresses]
  (let [members (set (map :slot-id (:fn-slots external)))
        aliases (into #{} (keep (fn [{:keys [id source-slot-id]}]
                                  (when (and (members id) (uuid? source-slot-id)) id)))
                      (:slots external))
        inherited? (fn [id slot]
                     (loop [id id seen #{}]
                       (when (seen id) (reject!))
                       (when-let [row (or (parents id) (get-in installed [:fns id]))]
                         (or (some #(= slot (:slot-id %)) (get-in installed [:members (:input-type-fn-id row)]))
                             (recur (first (:parent-ids row)) (conj seen id))))))]
    (into #{} (for [{:keys [kind fn-id slot-id ref-fn-id value-present]} records
                    :when (and (= :binding kind) (or ref-fn-id value-present) (aliases slot-id))
                    :let [base (first (:parent-ids (owners fn-id)))]
                    :when (and (parents base) (not (inherited? base slot-id))
                               (not (some #{slot-id} (vals (addresses fn-id)))))]
                [fn-id slot-id]))))


(defn- positions
  "Persist the same order irrespective of query or source traversal order."
  [slots]
  (let [ordered (sort slots)]
    (when-not (= (count ordered) (count (set ordered))) (reject!))
    (zipmap ordered (range))))


(defn links
  [owners groups external]
  (let [fields (into #{} (keep #(when (:source-slot-id %) (:id %))) (:slot groups))
        origins (into {} (map (juxt :slot-id :fn-id)) (:fn-slot groups))
        by-owner (group-by :fn-id (:fn-slot groups))
        selected (for [{:keys [id fn-id slot-id ref-fn-id value-present]} (:binding groups)
                       :when (or (and (fields slot-id) (not= fn-id (origins slot-id)))
                                 (and (contains? external [fn-id slot-id]) (not (fields slot-id)) (empty? (by-owner fn-id))))]
                   (do
                     (when-not (and (owners fn-id) (or (contains? external [fn-id slot-id]) (owners (origins slot-id)))
                                    (or ref-fn-id value-present) (= id (ids/binding-id fn-id slot-id)) (empty? (by-owner fn-id)))
                       (reject!))
                     [fn-id slot-id]))]
    (for [[owner claims] (group-by first selected)
          [slot position] (positions (map second claims))]
      (member (owners owner) slot position))))


(defn projected-members
  "Only the exact shared membership of a bound argument can be omitted from
   compiler aliases. Reject missing fields, defaults, and partial captures."
  [owners by-type inputs members read!]
  (let [{shared true direct false} (group-by #(= (:id %) (ids/fn-slot-id (:fn-id %) (:slot-id %))) members)]
    (when (seq shared)
      (let [ids (set (map :slot-id shared))
            fields (into {} (map (juxt :id identity)) (read! :slot ids))
            edges (into {} (map (juxt :id identity)) inputs)
            order (update-vals (group-by :fn-id shared) #(positions (map :slot-id %)))]
        (doseq [{:keys [fn-id slot-id] :as link} shared
                :let [owner (owners (by-type fn-id))
                      edge (edges (ids/binding-id (:id owner) slot-id))]]
          (when-not (and (uuid? (:source-slot-id (fields slot-id)))
                         (= (:id owner) (:fn-id edge)) (= [slot-id] (:target-path edge))
                         (#{"value" "ref"} (:expression-kind edge))
                         (not-any? #(= fn-id (:fn-id %)) direct)
                         (= (member owner slot-id (get-in order [fn-id slot-id]))
                            (assoc (into {} (remove (comp nil? val)) (dissoc link :author-id :author-label)) :kind :fn-slot)))
            (reject!)))))
    (mapv #(update % :fn-id by-type) direct)))
