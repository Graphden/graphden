(ns graphden.input.offline-request-relays
  "Recover a single optional Ring request consumed by inherited alias initializers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as public]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-verified-aliases :as aliases]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private request-type
  (migration/derived-id :query-request-type (ids/fn-id "web.ring-adapter" :ring-request-shape)))


(defn- same-writer?
  [graph idx owner {:keys [slot-id]}]
  (let [source (get-in graph [:slot-map slot-id])
        old (get-in graph [:binding-by-fn-slot [owner slot-id]])
        row (get-in idx [:by-id (:id old)])
        [field :as path] (:target-path row)
        actual (get-in idx [:fields field])]
    (and old (= owner (:fn-id row)) (= [] (:scope-path row)) (= [field] path)
         (:source-slot-id source) (= (:source-slot-id source) (:source-slot-id actual))
         (= (:name source) (:name actual))
         (= (if (:value-present old) "value" "ref") (:expression-kind row))
         (= (mapv old [:value-present :value :ref-fn-id]) (mapv row [:value-present :value :ref-fn-id])))))


(defn- ports
  [graph uses id]
  (when (= #{:request} (:accepted (surface/surface-names id graph)))
    (mapv #(scoped/replay-address uses [(:uses %) [(:slot-id %)]])
          (:request (public/ownership graph id)))))


(defn- exact-reads?
  [graph uses idx owner scopes]
  (let [expected (ports graph uses owner)
        children (for [scope scopes
                       :let [id (get-in idx [:by-id (peek scope) :ref-fn-id])]]
                   (when id (mapv (fn [[path port]] [(into scope path) port]) (ports graph uses id))))]
    (and (seq expected) (every? seq children)
         (= (frequencies expected) (frequencies (apply concat children))))))


(defn- analyze
  [idx owner trusted]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen owner idx) owner trusted))]
    (when (= :checked (:status a)) a)))


(defn- optional-request?
  [analysis {[[owner scope] [id]] :address :as route}]
  (let [field (some #(when (= id (:id %)) %) (get-in analysis [:scopes scope :configured-contract :fields]))]
    (and owner (= id (:origin-field-id route)) (= :request (:name route) (:name field))
         (false? (:required route)) (false? (:required field))
         (= (:type route) (:type field)) (contains? field :default) (nil? (:default field)))))


(defn- relay
  [idx graph uses owner original trusted stamp]
  (try
    (let [members (aliases/aliases graph owner)
          input (get-in idx [:fns owner :input-type-fn-id])
          slots (get-in idx [:members input])
          field (migration/derived-id :archived-request-field owner)]
      (when (and (seq members) input stamp (not (:deleted-at stamp))
                 (not (get-in idx [:fields field]))
                 (not-any? #(= "request" (get-in idx [:fields (:slot-id %) :name])) slots)
                 (every? (partial same-writer? graph idx owner) members)
                 (original #(= #{:request} (:accepted (surface/surface-names owner graph)))))
        (let [a (analyze idx owner trusted)
              leaves (filter #(= :input-field (:kind %)) (vals (get-in a [:public-input :routes])))
              paths (sort (map (fn [{[[_ scope] path] :address}] [scope path]) leaves))
              scopes (map first paths)
              roots (into #{} (map #(get-in graph [:binding-by-fn-slot [owner (:slot-id %)] :id])) members)]
          (when (and (seq leaves) (every? (partial optional-request? a) leaves)
                     (every? (fn [[scope path]] (and (seq scope) (roots (first scope)) (= 1 (count path)))) paths)
                     (apply = (map :type leaves))
                     (original #(exact-reads? graph uses idx owner scopes)))
            {:owner owner :name "request" :stamp stamp :type (:type (first leaves))
             :slot {:id field :name "request" :type-fn-id request-type :required false}
             :member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :input-default {:value nil}}
             :position (inc (reduce max -1 (keep :position slots)))
             :reads (mapv (fn [[scope path]]
                            {:id (migration/derived-id :archived-request-relay owner scope path)
                             :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                             :value-present false :projection-scope-path [] :projection-path [field]}) paths)}))))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"}
                           (some-> error ex-data :type namespace))
        (throw error)))))


(defn- checked?
  [idx trusted {:keys [owner type slot]}]
  (try
    (let [a (analyze idx owner trusted)
          [field :as fields] (get-in a [:public-input :root :fields])]
      (and (= 1 (count fields)) (= [[owner []] [(:id slot)]] (:address field))
           (= type (:type field)) (optional-request? a field)))
    (catch clojure.lang.ExceptionInfo error
      (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        (throw error)))))


(defn- targeted
  [idx]
  (into #{} (comp (mapcat #(concat (:scope-path %) (:projection-scope-path %)))
                  (keep #(get-in idx [:by-id % :ref-fn-id]))) (vals (:by-id idx))))


(defn- innermost-relays
  "Restore the innermost request first. Its new public port replaces the
   leaf addresses observed by an enclosing writer. That writer must then
   prove forwarding against the new port in its own migration step."
  [idx claims]
  (let [owners (set (map :owner claims))]
    (filterv (fn [{:keys [reads]}]
               (not-any? #(owners (get-in idx [:by-id % :ref-fn-id]))
                         (mapcat :scope-path reads)))
             claims)))


(defn replay
  "Require the same physical readers at each archived cut. Do not move
   caller-owned overrides or clear a parent or sibling's diagnostic."
  [source plan {:keys [graph latest cuts births]} original trusted]
  (let [pending (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan))]
    (if (and (seq pending) graph (= 1 (count (:branch source))))
      (let [target (revisions/structured-target-at source plan)
            idx (ordinary/index-target (target latest) {})
            uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                   (:id (first (:branch source))))
            stamps (group-by :fn-id (:fn-version source))
            occupied (targeted idx)
            g (graph latest)
            candidates (into [] (keep (fn [id]
                                        (let [[stamp :as versions] (stamps id)]
                                          (when (and (= 1 (count versions)) (= (births id) (:change-revision stamp))
                                                     (contains? cuts (births id)) (not (occupied id)))
                                            (relay idx g uses id original trusted stamp)))))
                             (sort pending))
            candidates (innermost-relays idx candidates)
            install (fn [claims]
                      (ordinary/install-group source (update-in plan [:additions :slot] into (map :slot claims))
                                              claims (constantly true)))]
        (if-let [candidate (install candidates)]
          (let [after (revisions/structured-target-at source candidate)
                accepted (reduce
                           (fn [claims cut]
                             (if (some #(<= (births (:owner %)) cut) claims)
                               (let [before (if (= latest cut) idx (ordinary/index-target (target cut) {}))
                                     blocked (if (= latest cut) occupied (targeted before))
                                     result (ordinary/index-target (after cut) {})
                                     old (graph cut)]
                                 (filterv (fn [{:keys [owner stamp] :as claim}]
                                            (or (< cut (births owner))
                                                (and (not (blocked owner))
                                                     (or (= latest cut) (= claim (relay before old uses owner original trusted stamp)))
                                                     (checked? result trusted claim)))) claims))
                               claims))
                           candidates (rseq cuts))
                ids (set (map :owner accepted))]
            (if (= candidates accepted)
              (update candidate :exceptions #(filterv (fn [{:keys [id code]}]
                                                        (not (and (= code :rename-projection-required) (ids id)))) %))
              plan))
          plan))
      plan)))
