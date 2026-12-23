(ns graphden.input.offline-try-captures
  "Locate empty try annotations at the exact native read already supplied by an enclosing writer."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private attempt (ids/fn-id "core.system" :try))
(def ^:private body (ids/slot-id attempt :body))


(defn body-reader
  "Recover the unique native read below the original try body callback."
  [graph owner {:keys [slot-id]}]
  (when (and (= [attempt] (get-in graph [:fn-map owner :parent-ids]))
             (empty? (:accepted (surface/surface-names owner graph))))
    (let [[reader & others] (filter #(= slot-id (:slot-id %)) (:readers (routes/absent-reader-ownership graph owner)))
          edge (get-in graph [:binding-by-fn-slot [owner body]])]
      (when (and reader (empty? others) (nil? (:item-id reader))
                 (= (:id edge) (first (:uses reader)) (ids/binding-id owner body))
                 (= [[owner body (:ref-fn-id edge) (:id edge)]] (:callbacks reader)))
        reader))))


(defn- matches-reader?
  [by-id owner scope {:keys [scope-path]}]
  (let [offset (- (count scope-path) (count scope))]
    (and (pos? offset)
         (= owner (:ref-fn-id (by-id (nth scope-path (dec offset)))))
         (= scope (subvec scope-path offset)))))


(defn- unchanged?
  [writer stamp row versions]
  (let [shape (-> writer
                  (dissoc :slot-id :list-closed :list-append)
                  (assoc :scope-path [] :target-path [(:slot-id writer)] :expression-kind nil))
        version (-> stamp
                    (dissoc :slot-id :binding-id :list-closed :list-append)
                    (assoc :scope-path [] :target-path [(:slot-id writer)] :expression-kind nil
                           :input-binding-id (:id writer)))]
    (and stamp (false? (:value-present writer))
         (not-any? some? (map writer [:org-id :ref-fn-id :value :type-override-fn-id :resolver-fn-id
                                      :terminal :required :description :list-append :list-closed]))
         (= shape row) (= [version] versions))))


(defn- relocation
  [{:keys [target history trusted provenance lists projections versions origins]} {:keys [fn-id slot-id id] :as writer}]
  (let [{:keys [by-id]} target
        row (by-id id)
        stamp (ordinary/archived-writer-stamp provenance writer)
        path [slot-id]]
    (when (and (= id (origins [[fn-id []] path])) (unchanged? writer stamp row (versions id)))
      (when-let [reader (body-reader ((:graph history) (:latest history)) fn-id writer)]
        (let [[scope] (scoped/replay-address lists [(:uses reader) path])
              [projection & others] (filter (partial matches-reader? by-id fn-id scope) (projections path))
              address [[fn-id scope] path]]
          (when (and projection (empty? others)
                     (contains? trusted (:fn-id reader))
                     (= (:fn-id reader) (:ref-fn-id (by-id (peek scope))))
                     (not (contains? origins address))
                     (not-any? #(= [scope path] ((juxt :scope-path :target-path) %)) (get-in target [:bindings fn-id]))
                     (revisions/same-readers? history fn-id writer reader body-reader))
            (try
              (inputs/validate-row! (assoc target :bindings by-id) (assoc row :scope-path scope))
              [id scope]
              (catch clojure.lang.ExceptionInfo error
                (when-not (= :input/invalid-row (:type (ex-data error))) (throw error))))))))))


(defn- relocate
  [plan scopes]
  (let [move (fn [id row] (if-let [scope (scopes id)] (assoc row :scope-path scope) row))]
    (-> plan
        (update :exceptions #(filterv (fn [{:keys [code id]}] (not (and (= :cross-reference-input code) (scopes id)))) %))
        (update-in [:additions :input-binding] #(mapv (fn [row] (move (:id row) row)) %))
        (update-in [:additions :input-binding-version] #(mapv (fn [row] (move (:input-binding-id row) row)) %))
        (update-in [:mapping :binding-origins]
                   #(into {} (map (fn [[[[owner scope] path] id]] [[[owner (get scopes id scope)] path] id])) %)))))


(defn replay
  "Restore reachable values first. Move only inert annotations whose unique physical
   reader has just been proved by that same replay, preserving all writer identities."
  [source plan history with-original trusted roots]
  (let [restored (ordinary/replay-reachable-value-captures source plan history with-original trusted roots)]
    (if (identical? plan restored)
      plan
      (let [target (ordinary/index-target source restored)
            old (into #{} (map :id) (get-in plan [:additions :input-binding]))
            projections (filter #(and (= "projection" (:expression-kind %)) (not (old (:id %))))
                                (get-in restored [:additions :input-binding]))
            issues (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions restored))
            parents (into #{} (mapcat :parent-ids) (:fn source))
            candidates (filter #(and (issues (:id %)) (not (parents (:fn-id %)))
                                     (= [attempt] (get-in target [:fns (:fn-id %) :parent-ids])))
                               (:binding source))
            branch (get-in source [:branch 0 :id])
            lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
            context {:target target :history history :trusted trusted
                     :provenance {:branch branch :writers (group-by :binding-id (:binding-version source))
                                  :functions (group-by :fn-id (:fn-version source))}
                     :origins (get-in restored [:mapping :binding-origins])
                     :versions (group-by :input-binding-id (get-in restored [:additions :input-binding-version]))
                     :lists (scoped/list-uses source (:by-id target) lists branch)
                     :projections (group-by :target-path projections)}
            scopes (with-original #(into {} (keep (partial relocation context)) candidates))]
        (if (seq scopes) (relocate restored scopes) restored)))))
