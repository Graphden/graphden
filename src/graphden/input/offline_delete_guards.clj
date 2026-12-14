(ns graphden.input.offline-delete-guards
  "Keep the packaged delete's checked text arguments in the migrated rows."
  (:require
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]))


(def ^:private entity-type-source (ids/fn-id "web.crud" :_delete-apply-entity-type-str))
(def ^:private process-delete (ids/fn-id "web.crud" :process-delete-entity))
(def ^:private invalid-request (ids/fn-id "web.crud" :_delete-request-invalid?))
(def ^:private invalid-response (ids/fn-id "web.crud" :_delete-err-invalid-request))
(def ^:private text (ids/primitive-fn-id :text))
(def ^:private consumers
  (mapv (fn [[owner parent]]
          (let [owner (ids/fn-id "web.crud" owner)
                parent (ids/fn-id "web.crud" parent)
                port (ids/slot-id parent :entity-type)]
            [(ids/binding-id owner port) owner parent port]))
        [[:_delete-apply-existing :get-entity]
         [:_delete-apply-do-delete :delete-entity]
         [:_delete-pkg-guard-reason :pkg-delete-guard-reason]]))


(defn- starts-with-validation?
  [history bindings stamps]
  (let [conditional (ids/fn-id "core.logic" :cond)
        port (ids/slot-id conditional :clauses)
        binding (get bindings (ids/binding-id process-delete port))
        leading-items (fn [graph owner writer]
                        (when (= [conditional] (get-in graph [:fn-map owner :parent-ids]))
                          (mapv (juxt :position :ref-fn-id :value)
                                (take 2 (get-in graph [:items-by-binding (:id writer)])))))]
    (and (ordinary/archived-writer-stamp stamps binding)
         (revisions/same-readers? history process-delete binding
                                 [[0 invalid-request nil] [1 invalid-response nil]] leading-items))))


(defn replay
  "Add text assertions to the original three reference uses and their migrated versions."
  [source plan history]
  (let [[branch & siblings] (:branch source)
        bindings (into {} (map (juxt :id identity)) (:binding source))
        functions (into {} (map (juxt :id identity)) (:fn source))
        stamps {:branch (:id branch)
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        target (into {} (map (juxt :id identity)) (get-in plan [:additions :input-binding]))
        versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
        stamp-cols [:branch-id :change-id :change-revision]
        shape [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id :value-present]
        proved? (fn [[id owner parent port]]
                  (let [binding (get bindings id)
                        stamp (ordinary/archived-writer-stamp stamps binding)
                        [version & later] (versions id)
                        expected [owner [] [port] "ref" entity-type-source nil false]]
                    (and stamp version (target id) (= [parent] (:parent-ids (functions owner)))
                         (= [owner port entity-type-source nil false]
                            ((juxt :fn-id :slot-id :ref-fn-id :type-override-fn-id :value-present) binding))
                         (empty? later) (nil? (:deleted-at version))
                         (= (mapv stamp stamp-cols) (mapv version stamp-cols))
                         (= expected (mapv (target id) shape) (mapv version shape)))))]
    (if (and branch (empty? siblings) (nil? (:base-branch-id branch)) (empty? (:branch-merge source))
             (every? proved? consumers) (starts-with-validation? history bindings stamps))
      (let [ids (into #{} (map first) consumers)
            assert-text (fn [id-key rows]
                          (mapv #(cond-> % (ids (id-key %)) (assoc :type-override-fn-id text)) rows))]
        (-> plan
            (update-in [:additions :input-binding] (partial assert-text :id))
            (update-in [:additions :input-binding-version] (partial assert-text :input-binding-id))))
      plan)))
