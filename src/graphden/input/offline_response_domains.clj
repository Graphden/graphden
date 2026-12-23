(ns graphden.input.offline-response-domains
  "Recover the published HTML response domains for an installed package
   that still stores its original keyword header. Never rewrite a value."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(def ^:private response (ids/fn-id "web.crud" :html-error-response))


(def ^:private parameters (set (map #(ids/slot-id response %) [:status :reason])))


(defn- same?
  [a b]
  (migration/same-edn? a b))


(defn- header-operand
  [{:keys [installed original target stock verified-map-items]} helper contract]
  (let [frame (installed helper)
        items (nth frame 4 nil)
        [item & more] (filter #(= {:Content-Type "text/html; charset=utf-8"} (:value %)) items)
        row (get-in target [:by-id (:id item)])
        builder (get-in target [:by-id (:binding-id item) :ref-fn-id])
        expected (when item (update item :value update-keys name))]
    (when (and item (empty? more) (= builder (:fn-id row)) (= (:value item) (:value row))
               (= "value" (:expression-kind row)) (= [] (:scope-path row)) (:value-present row)
               (same? (original helper) (assoc frame 4 (replace {item expected} items)))
               (contains? verified-map-items (:id item))
               (same? (contract stock builder) (contract target builder))
               (= [row] (get-in target [:bindings builder])))
      item)))


(defn- result-domain
  [{:keys [target stock histories source root]} plan]
  (let [id (get-in target [:fns response :return-type-fn-id])
        row (some #(when (= id (:id %)) %) (:fn source))
        birth (revisions/single-root-event root (get-in histories [:fn response]))
        event (revisions/single-root-event root (get-in histories [:fn id]))
        members (get-in target [:members id])
        signature #(mapv (fn [m] (dissoc m :author-id :author-label)) (sort-by :id %))
        constraint (get-in stock [:fns id :constraint])]
    (when (and id row event birth (= id (:return-type-fn-id birth))
               (not (pos? (compare (:created-at event) (:created-at birth))))
               (nil? (:constraint row)) (nil? (:constraint event))
               (= id (get-in stock [:fns response :return-type-fn-id]))
               (receipt/receipt? constraint)
               (= #{response} (into #{} (keep #(when (= id (:return-type-fn-id %)) (:id %))) (:fn source)))
               (not-any? #(and (= id (:return-type-fn-id %)) (not= response (:fn-id %))) (:fn-version source))
               (not-any? #(= id (:type-fn-id %)) (:slot source))
               (not-any? #(= id (:type-override-fn-id %)) (concat (:binding source) (:binding-version source)))
               (not-any? #(= id (:id %)) (get-in plan [:changes :fn]))
               (not-any? #(= id (:fn-id %)) (get-in plan [:changes :fn-version]))
               (= 3 (count members))
               (same? (signature members) (signature (get-in stock [:members id])))
               (every? #(and (revisions/single-root-event root (get-in histories [:fn-slot (:id %)]))
                             (same? (get-in stock [:fields (:slot-id %)]) (get-in target [:fields (:slot-id %)]))) members))
      [(assoc row :constraint constraint) (assoc event :constraint constraint)])))


(defn- nullable-reason
  "A child can rename the optional reason field. Preserve its identity
   and its one original empty writer, including explicit nil arguments."
  [{:keys [source target installed projected root]} plan {:keys [owner input] :as frame}]
  (let [[field & more] (get-in installed [owner 2])
        slot (:id field)
        reason (ids/slot-id response :reason)]
    (when (and (= [response] (get-in target [:fns owner :parent-ids]))
               (empty? more) (uuid? slot) (string? (:name field))
               (= slot (ids/slot-id owner (:name field))) (false? (:required field))
               (= reason (:source-slot-id field)) (= (ids/primitive-fn-id :text) (:type-fn-id field)))
      (let [local (some #(when (= slot (:id %)) %) (:slot source))
            [writer & extras] (filter #(= [reason] (:target-path %)) (get-in target [:bindings owner]))
            event (revisions/single-root-event root (projected (:id writer)))
            member? #(= slot (:slot-id %))]
        (when (and (= local (get-in target [:fields slot])) (nil? (:org-id local))
                   (= [owner] (mapv :fn-id (filter member? (:fn-slot-version source))))
                   (= #{owner input} (into #{} (keep #(when (member? %) (:fn-id %))) (mapcat val (:members target))))
                   (not-any? member? (:binding-version source))
                   (not-any? #(= slot (:source-slot-id %)) (:slot source))
                   (not-any? #(= slot (:id %)) (get-in plan [:changes :slot]))
                   (empty? extras) event (= owner (:fn-id event) (:fn-id writer))
                   (= [] (:scope-path writer) (:scope-path event)) (= [reason] (:target-path event))
                   (not-any? #(or (:expression-kind %) (:value-present %) (:type-override-fn-id %)) [writer event]))
          (assoc frame :response-field (assoc local :type-fn-id (ids/fn-id "core.refinements" :nullable-text))
                 :edits {(:id writer) {:expression-kind "projection" :projection-scope-path [] :projection-path [slot]}}))))))


(defn- domain-frame
  [{:keys [installed original target stock root input-events member-events] :as ctx} id helper item routes events]
  (let [frame (installed id)
        input (get-in target [:fns id :input-type-fn-id])
        members (get-in target [:members input])
        constraint (get-in stock [:fns input :constraint])
        defaults (into {} (keep #(when (parameters (:slot-id %)) [(:id %) {:input-default {:value nil}}])) members)
        original-frame (if (= id helper) (update frame 4 #(remove #{item} %)) frame)
        stamps (events ctx original-frame nil)]
    (when (and stamps (or (= id helper) (same? frame (original id)))
               (nil? (get-in target [:fns input :constraint])) (receipt/receipt? constraint)
               (revisions/single-root-event root (input-events input))
               (= (if (= id helper) 0 2) (count defaults))
               (every? #(and (nil? (:input-default %)) (revisions/single-root-event root (member-events (:id %))))
                       (filter #(defaults (:id %)) members)))
      {:owner id :input input :defaults defaults :constraint constraint :routes routes :events stamps
       :steps (into {} (map #(vector % (first (get-in ctx [:projected %])))) (mapcat :scope-path routes))})))


(defn propose
  "A package receipt is usable only with both original alias reads, the
   isolated response descriptor and the exact installed header history."
  [{:keys [installed target stock projected] :as ctx} plan {:keys [contract events add-frame route?]}]
  (when (and (get installed response) (some #(and (= response (:id %)) (= :rename-projection-required (:code %)))
                                            (:exceptions plan)))
    (let [routes (vec (remove #(get-in target [:by-id (:id %)]) (get-in stock [:bindings response])))
          source (fn [r] (first (:projection-path r)))
          step #(first (:scope-path %))
          status (ids/slot-id response :status)
          helper (get-in target [:by-id (step (first (filter #(= status (source %)) routes))) :ref-fn-id])]
      (when (and helper (installed helper) (= 2 (count routes)) (= parameters (set (map source routes)))
                 (every? #(and (route? %) (= "projection" (:expression-kind %))
                               (= [] (:projection-scope-path %)) (= [(source %)] (:projection-path %))
                               (= [(get-in target [:fields (source %) :source-slot-id])] (:target-path %))
                               (= 1 (count (:scope-path %))) (not (projected (:id %)))
                               (revisions/single-root-event (:root ctx) (projected (step %)))) routes))
        (when-let [item (header-operand ctx helper contract)]
          (when-let [[row version] (result-domain ctx plan)]
            (let [children (keep (fn [[id [f]]] (when (= [response] (:parent-ids f)) id)) installed)
                  frames (into {} (keep (fn [id]
                                          (when-let [frame (domain-frame ctx id helper item (if (= id response) routes []) events)]
                                            (let [candidate (or (nullable-reason ctx plan frame) frame)]
                                              (when (same? (contract stock id) (contract (add-frame target candidate) id))
                                                [id candidate]))))) (concat [response helper] children))]
              (when (and (frames response) (frames helper))
                {:owner response :frames frames :row row :version version}))))))))
