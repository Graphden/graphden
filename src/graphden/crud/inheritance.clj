(ns graphden.crud.inheritance
  "Preview and atomic apply for inheritance intents, preserving ordinary PUT."
  (:require
    [clojure.tools.logging :as log]
    [graphden.crud.entities.invalidation :as inval]
    [graphden.crud.inheritance.command :as command]
    [graphden.crud.inheritance.plan :as plan]
    [graphden.crud.inheritance.snapshot :as snap]
    [graphden.crud.request :as request]
    [graphden.crud.type-check :as tc]
    [graphden.crud.validation :as validation]
    [graphden.input.access :as access]
    [graphden.input.storage :as inputs]
    [graphden.storage.graph-writer :as writer]
    [graphden.storage.protocol.core :as sp]
    [graphden.util.abort-shield :as shield]
    [graphden.versioning.branch-local :as bl]
    [graphden.versioning.storage.core :as vs]
    [graphden.versioning.storage.resolution :as res]
    [graphden.web.errors :as errors]))


(def parse-command command/parse-command)


(defn- prepare-plan
  [ctx storage view command]
  (res/call-with-fresh-memos #(plan/build (assoc ctx :storage storage) storage view command)))


(defn- with-fingerprint
  [basis {:keys [model rows] :as item}]
  (if (:allowed model)
    (assoc-in item [:model :expected-state] (snap/fingerprint basis (:request model) rows))
    item))


(defn- fresh-plan
  [ctx storage view command]
  (let [item (prepare-plan ctx storage view command)
        basis (when (get-in item [:model :allowed])
                (snap/fingerprint-basis storage view (:rows item)))]
    (plan/checked-descendants ctx storage (with-fingerprint basis item))))


(defn- ancestor-order
  "Nearest ancestors first, preserving each parent's declared order. Diamond
   joins appear once so the picker offers one identity per candidate."
  [rows source-id]
  (loop [frontier [source-id] seen #{} result []]
    (if (empty? frontier)
      result
      (let [new-ids (vec (distinct (remove seen frontier)))
            seen (into seen new-ids)]
        (recur (into [] (mapcat #(get-in rows [% :parent-ids])) new-ids)
               seen (into result new-ids))))))


(defn- candidates
  [ctx storage command]
  (let [target (snap/required-fn storage (:target-fn-id command))
        edge-index (plan/selected-parent-index! target command)
        source (snap/required-fn storage (:source-fn-id command))
        ancestor-rows (snap/closure storage [(:id source)])
        view (snap/namespace-view storage)
        descriptors (snap/descriptors view (vals ancestor-rows))]
    {:ok true
     :candidates
     (mapv (fn [id]
             (merge (get descriptors id) {:current? (= id (:id source))}
                    (:model (fresh-plan ctx storage view {:action "reparent" :kind "parent-edge"
                                                          :target-fn-id (:target-fn-id command)
                                                          :parent-ids (assoc (vec (:parent-ids target)) edge-index id)}))))
           (ancestor-order ancestor-rows (:id source)))}))


(defn- batch-rows
  [plans]
  (let [rows (reduce (fn [result {:keys [rows]}]
                       (reduce-kv (fn [result entity entries]
                                    (update result entity (fnil merge {})
                                            (into {} (map (juxt :id identity)) entries)))
                                  result rows)) {} plans)]
    (update-vals rows #(vec (vals %)))))


(defn- dependent-batch-targets?
  [plans]
  (let [target-ids (set (map (comp :id :target) plans))]
    (some (fn [{:keys [target rows]}]
            (some #(and (not= (:id target) (:id %))
                        (contains? target-ids (:id %))) (:fn rows)))
          plans)))


(defn- colliding-batch-identities?
  [plans]
  (let [target-ids (set (map (comp :id :target) plans))
        clone-ids (mapcat #(map :id (get-in % [:clones :fn])) plans)]
    (or (not= (count clone-ids) (count (set clone-ids)))
        (some target-ids clone-ids))))


(defn- row-ids
  [rows]
  (->> rows (map :id) distinct (sort-by str) vec))


(defn- batch-write-set
  [plans]
  {:fn (row-ids (concat (map :target plans) (mapcat #(get-in % [:clones :fn]) plans)))
   :input-binding (row-ids (concat (mapcat :orphans plans)
                                   (mapcat #(get-in % [:clones :input-binding]) plans)))})


(defn- prepare-batch
  [ctx storage command]
  (let [view (snap/namespace-view storage)
        items (mapv #(prepare-plan ctx storage view %) (:commands command))
        rows (batch-rows items)
        basis (when (seq rows) (snap/fingerprint-basis storage view rows))
        plans (mapv (partial with-fingerprint basis) items)
        targets (mapv :model plans)
        refusal (some #(when-not (:allowed %) %) targets)
        related? (and (not refusal) (dependent-batch-targets? plans))
        collision? (and (not refusal) (colliding-batch-identities? plans))]
    (cond
      refusal {:model {:ok true :action "batch" :allowed false :targets targets
                       :type (:type refusal) :reason (:reason refusal)}}
      related? {:model {:ok true :action "batch" :allowed false :targets targets
                        :type :inheritance/batch-dependent-targets
                        :reason "Targets depend on one another; split this batch into independent changes"}}
      collision? {:model {:ok true :action "batch" :allowed false :targets targets
                          :type :inheritance/batch-identity-collision
                          :reason "Batch changes create overlapping function identities"}}
      :else (let [normalized (assoc command :commands (mapv (comp :request :model) plans))
                  read-set (update-vals rows row-ids)
                  write-set (batch-write-set plans)
                  read-ids (:fn read-set)
                  write-ids (:fn write-set)
                  orphan-ids (vec (mapcat #(get-in % [:model :orphan-binding-ids]) plans))]
              {:plans plans :rows rows
               :model {:ok true :action "batch" :allowed true :request normalized
                       :targets targets :read-set read-set :write-set write-set
                       :read-fn-ids read-ids :write-fn-ids write-ids
                       :orphan-binding-ids orphan-ids
                       :expected-state (snap/fingerprint basis normalized rows)}}))))


(defn- batch-plan
  [ctx storage command]
  (plan/checked-descendants ctx storage (prepare-batch ctx storage command)))


(defn- with-writer
  [ctx operation]
  (binding [vs/*enforce-require-merge?* true]
    (inputs/with-binding-transaction! (request/require-storage ctx) operation)))


(defn preview
  [ctx command]
  (with-writer ctx
    (fn [storage]
      (case (:action command)
        "candidates" (candidates ctx storage command)
        "batch" (:model (batch-plan ctx storage command))
        (:model (fresh-plan ctx storage (snap/namespace-view storage) command))))))


(defn- checked-result
  [result]
  (or result (plan/reject! :inheritance/write-refused "The decorated storage refused this write")))


(defn- write-expression!
  [storage action {:keys [fn-id id] :as row}]
  (let [version (when-not (= :bind action)
                  (or (get (inputs/binding-versions storage {id fn-id}) id)
                      (plan/reject! :inheritance/stale-preview "An input expression has changed")))
        proof (inputs/binding-proof storage action row version)]
    (inputs/binding-call storage :write fn-id id proof
                         #(access/with-binding-write fn-id id
                                                     (fn []
                                                       (checked-result
                                                         (case action
                                                           :bind (sp/create-entity storage :input-binding row)
                                                           :edit (sp/update-entity storage :input-binding id (select-keys row [:ref-fn-id]))
                                                           :remove (binding [vs/*tombstone-delete?* true]
                                                                     (sp/delete-entity storage :input-binding id)))))))))


(defn- create-clone!
  [storage clones]
  (doseq [{:keys [id input-type-fn-id] :as row} (:fn clones)]
    (when-let [rejection (validation/write-rej storage :fn row)]
      (plan/reject! (:type rejection) (:reason rejection)))
    (binding [access/*package-input-types* {id input-type-fn-id}]
      (inputs/authorized-call storage {:operation :extend :phase :write :child row}
                              #(do (writer/assert-creation-authorized! storage row (:branch-id storage))
                                   (checked-result (sp/create-entity storage :fn row))))))
  (doseq [row (:input-binding clones)]
    (when-let [rejection (validation/write-rej storage :input-binding row)]
      (plan/reject! (:type rejection) (:reason rejection)))
    (write-expression! storage :bind row)))


(defn- verify-preview!
  [plan command]
  (let [model (:model plan)]
    (when-not (:allowed model)
      (plan/reject! (:type model) (:reason model)))
    (when-not (and (string? (:expected-state command))
                   (= (:expected-state command) (:expected-state model)))
      (plan/reject! :inheritance/stale-preview "The graph changed. Review a fresh preview before applying"))
    (when-not (= (set (:accepted-orphan-binding-ids command))
                 (set (:orphan-binding-ids model)))
      (plan/reject! :inheritance/orphans-not-accepted "Accept exactly the orphan bindings shown in this preview"))))


(defn- apply-plan!
  [storage plan command]
  (verify-preview! plan command)
  (create-clone! storage (:clones plan))
  (doseq [row (sort-by (juxt #(= "ref" (:expression-kind %)) (comp - count :scope-path))
                       (:orphans plan))]
    (write-expression! storage :remove row))
  (if-let [row (:replacement plan)]
    (do (write-expression! storage :edit row)
        (let [frozen (snap/collect storage [(:fn-id row)])]
          (when-not (= (:ref-fn-id row) (get-in frozen [:bindings (:id row) :ref-fn-id]))
            (plan/reject! :inheritance/write-refused "The own reference replacement did not land"))))
    (let [id (:id (:target plan))
          parents (:parent-ids (get-in plan [:changes :fn id]))
          input (get-in plan [:input-change :input-type-fn-id])
          changes (merge {:parent-ids parents} (:input-change plan))
          write! #(checked-result (sp/update-entity storage :fn id changes))
          _ (if input (binding [access/*package-input-types* {id input}] (write!)) (write!))
          saved (sp/read-entity storage :fn id)]
      (when-not (and (= (vec parents) (vec (:parent-ids saved)))
                     (or (nil? (:input-change plan)) (= input (:input-type-fn-id saved))))
        (plan/reject! :inheritance/write-refused "The parent replacement did not land"))))
  (let [command (:command plan)
        clone-id (:proposed-fn-id command)
        target-id (:id (:target plan))
        publication-ids (into [target-id] (map :id) (get-in plan [:clones :fn]))]
    {:response (cond-> {:ok true :action (:action command) :kind (:kind command)
                        :fn-id (or clone-id target-id) :target-fn-id target-id}
                 clone-id (assoc :created-fn-id clone-id)
                 (:selected plan) (assoc :binding-id (:id (:selected plan))))
     :publication-rows (mapv #(snap/required-fn storage %) publication-ids)}))


(defn- apply-batch!
  [storage batch command]
  (let [model (:model batch)]
    (when-not (:allowed model)
      (plan/reject! (:type model) (:reason model)))
    (when-not (and (string? (:expected-state command))
                   (= (:expected-state command) (:expected-state model)))
      (plan/reject! :inheritance/stale-preview "The batch changed. Review a fresh preview before applying"))
    (when-not (= (set (:accepted-orphan-binding-ids command))
                 (set (:orphan-binding-ids model)))
      (plan/reject! :inheritance/orphans-not-accepted
                    "Accept exactly the orphan bindings shown in this batch preview"))
    (let [results (mapv (fn [item]
                          (apply-plan! storage item
                                       (assoc (:command item)
                                              :expected-state (get-in item [:model :expected-state])
                                              :accepted-orphan-binding-ids
                                              (get-in item [:model :orphan-binding-ids]))))
                        (:plans batch))]
      {:response {:ok true :action "batch"
                  :target-fn-ids (mapv (comp :id :target) (:plans batch))
                  :targets (mapv :response results)}
       :publication-rows (vec (mapcat :publication-rows results))})))


(defn- publication-step!
  [warnings stage fn-id f]
  (try (f)
       (catch Exception e
         (log/warn e "Committed inheritance write needs publication refresh"
                   {:stage stage :fn-id fn-id})
         (swap! warnings conj {:stage stage :fn-id fn-id
                               :reason "The change committed; refresh the editor to reload derived state"})
         nil)))


(defn- publish!
  [ctx storage {:keys [response publication-rows]}]
  ;; Captured postimages permit invalidation even if another writer deletes a
  ;; row immediately after commit. Publication failures cannot undo the change.
  (let [warnings (atom [])]
    (res/forget-read-memos!)
    (publication-step! warnings :resolution nil #(bl/invalidate! (vs/unwrap storage)))
    (res/call-with-fresh-memos
      (fn []
        ;; Cache invalidation precedes every fallible type-check/notification.
        (doseq [row publication-rows]
          (publication-step! warnings :invalidate (:id row)
                             #(inval/invalidate! ctx storage :fn row)))
        (let [failed-ids (into #{} (keep #(when (= :invalidate (:stage %)) (:fn-id %))) @warnings)]
          (doseq [row publication-rows]
            ;; A failed local publication must be repaired by its echo too.
            ;; Another row can cover this request's bumps, so the epoch heal
            ;; alone cannot replace this explicit retry on the origin.
            (publication-step! warnings :notify (:id row)
                               #(inval/notify-after-write!
                                  ctx storage :fn :write
                                  (cond-> row
                                    (contains? failed-ids (:id row))
                                    (assoc :invalidate-origin? true))))))
        (let [type-warnings (into []
                                  (keep (fn [row]
                                          (some-> (publication-step!
                                                    warnings :type-check (:id row)
                                                    #(tc/type-check-fn-and-dependents! ctx storage (:id row)))
                                                  :diagnostic))) (reverse publication-rows))]
          (cond-> (assoc response :committed true)
            (seq type-warnings) (assoc :type-warnings type-warnings)
            (seq @warnings) (assoc :publication-warnings @warnings)))))))


(defn- transact!
  [ctx command]
  (try
    (with-writer ctx
      (fn [storage]
        (if (= "batch" (:action command))
          (apply-batch! storage (batch-plan ctx storage command) command)
          (apply-plan! storage (fresh-plan ctx storage (snap/namespace-view storage) command) command))))
    (catch clojure.lang.ExceptionInfo e
      (let [reason (or (:reason (ex-data e)) (ex-message e))]
        {:response {:ok false :committed false :type (:type (ex-data e))
                    :reason reason :error reason
                    :http-status (errors/status-for-ex-data (ex-data e))}}))))


(defn apply-operation!
  "Owned mutation and mandatory publication remain inseparable."
  [ctx command]
  (shield/run!
    (fn []
      (let [storage (request/require-storage ctx)
            result (transact! ctx command)]
        (if (get-in result [:response :ok])
          (publish! ctx storage result)
          (:response result))))))


(defn apply!
  "Native command facade; graph callers compose preview-only command policy."
  [ctx command]
  (if (= "candidates" (:action command))
    {:ok false :committed false :type :validation-error/inheritance-command
     :error "Candidates is a preview-only action" :http-status 400}
    (apply-operation! ctx command)))
