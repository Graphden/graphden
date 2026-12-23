(ns graphden.input.offline-service-calls
  "Restore service call arguments from the archived HTTP presets and their physical readers."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-shared-readers :as shared]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private calls
  {(ids/fn-id "web.service" :service-get) "get"
   (ids/fn-id "web.service" :service-post) "post"})


(def ^:private listener (ids/fn-id "web.service" :_service-listener-endpoint))
(def ^:private missing (ids/fn-id "web.service" :_service-missing-id))
(def ^:private family (conj (set (keys calls)) missing))
(def ^:private public-fields [:service :path :headers :body :auth-value :timeout-ms])


(defn- listener-edits
  [idx]
  (let [sort-id (:fn-id (get-in idx [:by-id #uuid "88474bd9-a9e0-5591-aafb-f2fe99448f2e"]))
        rows [(paths/slot idx sort-id "rows")]
        forwards (filter #(= rows (:target-path %)) (get-in idx [:bindings sort-id]))
        suffixes (set (map :scope-path forwards))
        groups (group-by first
                         (for [r (get-in idx [:bindings listener])
                               [n edge] (map-indexed vector (:scope-path r))
                               :when (= sort-id (get-in idx [:by-id edge :ref-fn-id]))]
                           [(subvec (:scope-path r) 0 (inc n)) r]))]
    (prove! (and (= 6 (count groups)) (= 3 (count forwards) (count suffixes)) (every? seq suffixes)))
    (mapv (fn [[via pairs]]
            (let [[r & others :as copies] (sort-by :id (map second pairs))
                  shape #(dissoc % :id :scope-path)]
              (prove! (and (= 3 (count copies))
                           (= suffixes (set (map #(subvec (:scope-path %) (count via)) copies)))
                           (apply = (map shape copies))
                           (every? #(= ["projection" [] rows rows false]
                                       (mapv % [:expression-kind :projection-scope-path :projection-path
                                                :target-path :value-present])) (concat forwards copies))))
              {:move [r (assoc r :scope-path via)] :drop others}))
          (sort-by key groups))))


(defn- duplicate-method
  [idx id]
  (let [input (get-in idx [:fns id :input-type-fn-id])
        parent (one (get-in idx [:fns id :parent-ids]))
        input-alias (paths/slot idx parent "method")
        preset (paths/local-row idx parent input-alias)
        native (get-in idx [:fields input-alias :source-slot-id])
        members (filter #(= "method" (get-in idx [:fields (:slot-id %) :name])) (get-in idx [:members input]))
        duplicate (one (filter #(= native (:slot-id %)) members))]
    (prove! (and (= 2 (count members)) (= #{input-alias native} (set (map :slot-id members)))
                 (every? #(and (zero? (:position %)) (nil? (:input-default %))) members)
                 (:value-present preset) (= (calls id) (:value preset))
                 (not-any? #(= [native] (:target-path %)) (get-in idx [:bindings id]))))
    duplicate))


(defn- without-method
  [source plan {:keys [id slot-id]}]
  (let [origin (get-in plan [:mapping :memberships id])
        remove-one (fn [key rows]
                     (let [r (one (filter #(= id (key %)) rows))]
                       (prove! (and (= slot-id (:slot-id r)) (nil? (:deleted-at r))))
                       (filterv #(not= r %) rows)))]
    (prove! (some #(= [(:id origin) (:fn-id origin) slot-id] (mapv % [:id :fn-id :slot-id])) (:fn-slot source)))
    (-> plan
        (update-in [:additions :fn-slot] (partial remove-one :id))
        (update-in [:additions :fn-slot-version] (partial remove-one :fn-slot-id))
        (update-in [:mapping :memberships] dissoc id))))


(defn- prepare
  [source plan idx]
  (let [edits (listener-edits idx)
        removed (mapcat :drop edits)
        edited (set (map :id (concat removed (map (comp first :move) edits))))
        service (paths/slot idx missing "service")
        value (paths/slot idx missing "value")
        row (paths/local-row idx missing value)
        project #(assoc % :expression-kind "projection" :projection-scope-path [] :projection-path [service])]
    (prove! (and (= 18 (count edited)) (not-any? (comp edited :id) (:binding source))
                 (not-any? #(some edited (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id idx)))
                 (= value (get-in idx [:fields service :source-slot-id]))
                 (= (:type-override-fn-id row) (get-in idx [:fields service :type-fn-id]))
                 (nil? (:expression-kind row)) (not (:value-present row)) (nil? (:ref-fn-id row))))
    (-> (reduce aliases/relocate (shared/prune plan removed) (map :move edits))
        (update-in [:additions :input-binding] changes/revise :id (:id row) project)
        (update-in [:additions :input-binding-version] changes/revise :input-binding-id (:id row) project)
        (as-> p (reduce (partial without-method source) p (map #(duplicate-method idx %) (keys calls)))))))


(defn- checked
  [idx trusted id]
  (let [a (:analysis (compile/compile-stored (view/collect-frozen id idx) id trusted))]
    (prove! (= :checked (:status a)))
    a))


(defn- readers
  [analysis graph uses id]
  (let [links (into {} (map (juxt :from :source)) (:projections analysis))
        leaves (into {} (keep (fn [{:keys [address kind] :as route}]
                                (when (and (= kind :input-field) (= 1 (count (second address))))
                                  [address route]))) (vals (get-in analysis [:public-input :routes])))
        sites (into {} (for [k public-fields]
                         [k (set (map (partial paths/terminal links uses id)
                                      (:readers (routes/supplied-reader-ownership graph id k))))]))]
    (prove! (and (= {:names public-fields :accepted (set public-fields)} (surface/surface-names id graph))
                 (= [7 1 1 1 1 1] (mapv #(count (sites %)) public-fields))
                 (= 12 (count leaves)) (= (set (keys leaves)) (set (mapcat val sites)))
                 (every? (fn [[k addresses]] (every? #(= k (:name (leaves %))) addresses)) sites)))
    (update-vals sites #(mapv leaves (sort %)))))


(defn- call-inputs
  [idx id ports]
  (let [input (get-in idx [:fns id :input-type-fn-id])
        headers (ids/slot-id id :caller-headers)
        field #(get-in % [:address 1 0])
        service (first (sort (map field (filter :required (:service ports)))))
        from (get-in idx [:fields (field (one (:headers ports)))])
        slot (assoc from :id headers :name "caller-headers" :source-slot-id nil)
        fields {:service service :path (field (one (:path ports))) :headers headers}
        label (fn [target name]
                {:id (migration/derived-id :service-label id target)
                 :fn-id id :scope-path [] :target-path [target] :public-name name :value-present false})]
    (prove! (and (uuid? service) (nil? (get-in idx [:fields headers]))
                 (= (set (range 6)) (set (map :position (get-in idx [:members input]))))
                 (every? #(= :fn-ref (:type %)) (:service ports))
                 (= :text (:type (one (:path ports)))) (= [:map :text :text] (:type (one (:headers ports))))))
    {:changes (mapv (fn [k n]
                      (let [f (fields k)]
                        (cond-> {:member {:id (ids/fn-slot-id input f) :slot-id f :fn-id input :position n}
                                 :rows (mapv (fn [{[[_ via] path] :address}] (paths/project id f [via path])) (ports k))}
                          (= k :headers) (assoc :slot slot))))
                    [:service :path :headers] [6 7 8])
     :labels [(label (paths/slot idx id "headers") "merged-headers")
              (label (paths/slot idx id "method") "preset-method")
              (label headers "headers")]}))


(defn- proposal
  [idx graph uses original trusted]
  (let [reader (original #(one (:readers (routes/supplied-reader-ownership graph missing :service))))]
    (prove! (and (= {:names [:service] :accepted #{:service}} (original #(surface/surface-names missing graph)))
                 (empty? (:uses reader)) (= (paths/slot idx missing "service") (:slot-id reader))))
    (mapv (fn [id]
            (let [a (checked idx trusted id)]
              (call-inputs idx id (original #(readers a graph uses id))))) (keys calls))))


(defn- install
  [source plan idx edits]
  (let [candidate (changes/install source plan idx (mapcat :changes edits) (keys calls) :service-input-version)]
    (changes/install-labels source candidate idx (mapcat :labels edits))))


(defn- restore
  [source plan {:keys [births latest graph cuts]} original trusted]
  (let [idx (ordinary/index-target source plan)
        birth (one (set (map births (concat [listener missing] (keys calls)))))
        prepared (prepare source plan idx)
        target (ordinary/index-target source prepared)
        uses (scoped/list-uses source (:by-id idx) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                               (get-in source [:branch 0 :id]))
        edits (proposal target (graph latest) uses original trusted)
        candidate (install source prepared target edits)
        before (revisions/structured-target-at source prepared)
        after (revisions/structured-target-at source candidate)]
    (prove! (contains? cuts birth))
    (doseq [cut (subseq cuts >= birth)]
      (let [current (ordinary/index-target (after cut) {})
            storage (assoc current :bindings (:by-id current))]
        (prove! (= edits (proposal (ordinary/index-target (before cut) {}) (graph cut) uses original trusted)))
        (prove! (= [:service] (mapv :name (get-in (checked current trusted missing) [:public-input :root :fields]))))
        (doseq [id (keys calls)]
          (doseq [row (get-in current [:bindings id])] (inputs/validate-row! storage row))
          (prove! (= public-fields
                     (mapv :name (get-in (checked current trusted id) [:public-input :root :fields])))))))
    (update candidate :exceptions #(filterv (fn [{:keys [code id]}]
                                              (not (and (= code :rename-projection-required) (family id)))) %))))


(defn- unverified?
  [error]
  (contains? #{"graphden.input.offline-reader-paths" "graphden.input.source-env-routes"
               "input" "types" "compile"} (some-> error ex-data :type namespace)))


(defn installed-frames
  "An installed listener may already have its own projections. Derive the
   service ports directly from that graph, leaving the listener untouched."
  [{:keys [graph target list-paths]} pending trusted]
  (when (every? pending (keys calls))
    (try
      (let [copies (mapv (partial duplicate-method target) (keys calls))
            clean (reduce (fn [t row] (update-in t [:members (:fn-id row)] #(remove #{row} %))) target copies)
            edits (proposal clean graph @list-paths (fn [f] (f)) trusted)]
        (mapv (fn [id copy {:keys [changes labels]}]
                {:owner id :input (:fn-id copy) :shadow copy
                 :slots (into {} (map (juxt :id identity)) (keep :slot changes))
                 :members (mapv :member changes)
                 :routes (into labels (mapcat :rows) changes)})
              (keys calls) copies edits))
      (catch clojure.lang.ExceptionInfo error
        (when-not (unverified? error) (throw error))))))


(defn replay
  [source plan history original trusted]
  (let [pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (if (and (:graph history) (= 1 (count (:branch source))) (every? pending family))
      (try (restore source plan history original trusted)
           (catch clojure.lang.ExceptionInfo error
             (if (unverified? error)
               plan
               (throw error))))
      plan)))
