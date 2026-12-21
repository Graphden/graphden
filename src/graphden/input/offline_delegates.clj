(ns graphden.input.offline-delegates
  "Check stored unary delegates against the published callback contract."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]
    [graphden.types.nominal :as nominal]))


(def ^:private invoke-id (ids/fn-id "core.system" :invoke))
(def ^:private func (ids/slot-id invoke-id :func))
(def ^:private arg (ids/slot-id invoke-id :arg))


(defn- whole-calls?
  "A caller addressing a field inside the new native declaration needs
   its own translation before it can use the installed delegate."
  [index owner]
  (let [rows (vals (:by-id index))
        calls (into #{} (keep #(when (= owner (:ref-fn-id %)) (:id %))) rows)]
    (not-any? #(some calls (concat (:scope-path %) (:projection-scope-path %))) rows)))


(defn- callback-type
  [{:keys [root histories target stock]} input result writer]
  (let [reference (fn [id] [nominal/tag (str id)])
        signature [:fn {:arg (reference input)} (reference result)]
        [type-id & more] (keep (fn [[id f]] (when (= signature (:constraint f)) id)) (:fns target))
        event (revisions/single-root-event root (get-in histories [:fn type-id]))]
    (when (and event (empty? more) (uuid? type-id) (uuid? input) (uuid? result)
               (= signature (get-in stock [:fns type-id :constraint]))
               (not (get-in target [:fns type-id :org-id]))
               (= (class (:created-at event)) (class (:created-at writer)))
               (not (pos? (compare (:created-at event) (:created-at writer)))))
      type-id)))


(defn evidence
  "Keep the local invoke and its original argument reference. Recover
   only the function type from an existing, unambiguous declaration."
  [{:keys [installed original target stock root histories projected] :as ctx} owner trusted]
  (let [[local members fields bindings items] (installed owner)
        [published _ ports writers operands] (original owner)]
    (when (and (= [invoke-id] (:parent-ids local)) (= [] (:parent-ids published))
               (= 1 (count fields) (count members)) (= 2 (count bindings) (count ports))
               (empty? items) (empty? writers) (empty? operands)
               (= (dissoc local :parent-ids) (dissoc published :parent-ids :return-type-fn-id)))
      (let [parameter (first fields)
            handler (some #(when (= (:id parameter) (:id %)) %) ports)
            request (some #(when (not= (:id parameter) (:id %)) %) ports)
            by-slot (into {} (map (juxt :slot-id identity)) bindings)
            direct (by-slot func)
            call (by-slot arg)
            reader (:ref-fn-id call)
            [source _ [field & extra]] (installed reader)
            birth (revisions/single-root-event root (get-in histories [:binding (:id direct)]))
            argument (revisions/single-root-event root (get-in histories [:binding (:id call)]))
            signature (get-in trusted [owner :signature])]
        (when (and direct call birth argument handler request field (empty? extra)
                   (= owner (:id local) (:id published))
                   (not-any? :org-id [local parameter source field birth argument])
                   (= func (:source-slot-id parameter)) (= (:name parameter) (:name handler))
                   (= (:id parameter) (:slot-id (first members)))
                   (true? (:required request)) (false? (:required parameter)) (false? (:required handler))
                   (= (:name request) (:name field)) (= (:type-fn-id field) (:type-fn-id request))
                   (= [(ids/fn-id "core.logic" :const)] (:parent-ids source))
                   (migration/same-edn? (installed reader) (original reader))
                   (= (:namespace-id local) (:namespace signature))
                   (= (keyword (:name local)) (:name signature))
                   (= #{(keyword (:name parameter)) (keyword (:name field))} (set (keys (:args signature))))
                   (= :any (get-in signature [:args (keyword (:name parameter))]))
                   (= direct {:id (:id direct) :fn-id owner :slot-id func :value-present false})
                   (= call {:id (:id call) :fn-id owner :slot-id arg :value-present false :ref-fn-id reader})
                   (uuid? reader) (= reader (:ref-fn-id argument))
                   (= arg (:slot-id argument)) (= owner (:fn-id argument))
                   (= (:id call) (:binding-id argument))
                   (= reader (get-in target [:by-id (:id call) :ref-fn-id]))
                   (= [arg] (get-in target [:by-id (:id call) :target-path]))
                   (= [] (get-in target [:by-id (:id call) :scope-path]))
                   (migration/same-edn? (migration/path-binding {} argument true)
                                        (revisions/single-root-event root (projected (:id call))))
                   (whole-calls? target owner) (whole-calls? stock owner))
          (when-let [type-id (callback-type ctx (:type-fn-id request) (:return-type-fn-id published) birth)]
            {:writer (:id direct) :parameter (:id parameter) :type-id type-id}))))))
