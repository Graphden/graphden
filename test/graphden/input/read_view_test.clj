(ns graphden.input.read-view-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.migration :as migration]
    [graphden.input.offline-forwarded-defaults :as defaults]
    [graphden.input.read-view :as view]
    [graphden.input.stock-source :as stock]
    [graphden.packages.records.ids :as ids]))


(defn- type-closure
  [root size]
  (let [types (vec (repeatedly size random-uuid))
        slots (mapv (fn [id] {:id (random-uuid) :type-fn-id id}) types)]
    {:fns (into {root {:id root}} (map #(vector % {:id %})) types)
     :fields (into {} (map (juxt :id identity)) slots)
     :members {root (mapv (fn [slot] {:slot-id (:id slot)}) slots)}
     :bindings {}}))


(defn- rejection-code
  [root snapshot]
  (try (view/collect-frozen root snapshot) nil
       (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(deftest stored-type-descriptors-have-a-separate-bounded-budget
  (let [root (random-uuid)
        snapshot (type-closure root 1024)
        others (disj (set (keys (:fns snapshot))) root)
        inheritance (assoc-in snapshot [:fns root :parent-ids] (vec others))
        stored-bodies (assoc snapshot :bindings
                             (into {} (map (fn [id] [id [{:id (random-uuid) :fn-id id}]])) others))]
    (is (= 1025 (count (:fns (view/collect-frozen root snapshot)))))
    (is (= :stored-input-function-limit (rejection-code root (type-closure root 1025))))
    (is (= :stored-input-function-limit (rejection-code root inheritance)))
    (is (= :stored-input-function-limit (rejection-code root stored-bodies)))))


(defn- check-packed-default
  [packed owner selection old operand]
  (let [field {:id old :name "query" :required true :type-fn-id (ids/primitive-fn-id :any)}
        new (defaults/optional-field-id old)
        fields {old (assoc field :id new :required false)}
        handler (get-in packed [:fns owner])
        index (-> packed (assoc :by-id {(:id selection) selection}) (assoc-in [:fields old] field))
        input (migration/derived-id :input-type owner)
        member {:id (random-uuid) :slot-id old :fn-id owner :position 0}
        copy (assoc member :id (migration/derived-id :membership owner (:id member)) :fn-id input)
        branch (random-uuid)
        stamp {:change-revision 100 :change-id (random-uuid) :branch-id branch}
        version (assoc stamp :id (random-uuid) :fn-id owner)
        source {:branch [{:id branch}] :fn-version [version] :fn-slot [member]
                :fn-slot-version [(assoc stamp :fn-slot-id (:id member))]}
        plan {:changes {:fn [handler] :fn-version [(assoc version :constraint (:constraint handler))]}
              :additions {:fn-slot [copy] :fn-slot-version [(merge copy stamp {:fn-slot-id (:id copy)})]
                          :input-binding [selection] :input-binding-version [(assoc stamp :input-binding-id (:id selection))]}
              :mapping {:input-types {input owner} :memberships {(:id copy) member}}}
        installed (defaults/install-defaults source plan index fields)
        changed (get-in installed [:changes :fn 0])
        expand #(:bindings (view/collect-frozen owner (assoc-in packed [:fns owner] %)))
        original (expand handler)]
    (is (= (assoc-in handler [:constraint 2 0 3 1] (str new)) changed))
    (is (= (assoc version :constraint (:constraint changed)) (get-in installed [:changes :fn-version 0])))
    (is (= (assoc-in original [operand :projection-path] [new]) (expand changed)))
    (is (= (get-in plan [:additions :input-binding-version]) (get-in installed [:additions :input-binding-version])))
    (is (nil? (defaults/install-defaults source plan index (assoc-in fields [old :id] (random-uuid)))))
    (is (nil? (defaults/install-defaults source plan (assoc index :by-id {}) fields)))
    (is (nil? (defaults/install-defaults source (assoc-in plan [:changes :fn-version 0 :id] (random-uuid)) index fields)))))


(defn- check-public-selector
  [indexed owner row selection]
  (let [{:keys [scope-path target-path id]} selection
        anchor (migration/derived-id :public-root owner scope-path target-path)
        reader {:id anchor :fn-id owner :scope-path scope-path :target-path target-path
                :public-root true :public-name "query" :value-present false}
        receipt (first (callback-map/entries row))
        encoded (callback-storage/encode-public-selector indexed owner receipt selection reader)
        stored (-> indexed
                   (assoc-in [:fns owner] (callback-map/pack row [encoded]))
                   (assoc :bindings {anchor reader}))]
    (is (= (str anchor) (get encoded 4)))
    (let [input (random-uuid)
          key (migration/derived-id :public-reader owner scope-path target-path)
          projection (-> reader (dissoc :public-name)
                         (assoc :id key :expression-kind "projection"
                                :projection-scope-path [] :projection-path target-path))
          shared (-> stored
                     (assoc-in [:fns owner :input-type-fn-id] input)
                     (assoc-in [:members input] [{:slot-id (first target-path)}])
                     (assoc-in [:fns owner :constraint 2 0 4] (str key))
                     (assoc :bindings {key projection}))]
      (is (callback-storage/direct-root-reader? shared projection))
      (doseq [changed [(update shared :members dissoc input)
                       (assoc-in shared [:fns owner :constraint 2 0 4] (str anchor))
                       (assoc-in shared [:fns owner :constraint 2 0 0] (str (random-uuid)))]]
        (is (not (callback-storage/direct-root-reader? changed projection))))
      (is (thrown? clojure.lang.ExceptionInfo
            (callback-storage/direct-root-reader? (assoc-in shared [:bindings key :target-path] [(random-uuid)]) projection)))
      (is (not (callback-storage/direct-root-reader? shared (assoc projection :projection-path [(random-uuid)])))))
    (let [ctx (view/collect-frozen owner (assoc stored :bindings {owner [reader]}))]
      (is (= callback-map/selector-id (get-in ctx [:bindings id :ref-fn-id])))
      (is (contains? (:fns ctx) callback-map/selector-id)))
    (is (= (assoc-in indexed [:bindings anchor] reader) (callback-storage/expand stored)))
    (is (= anchor (get-in (callback-storage/installed-source stored owner) [:selectors 0 :public-reader])))
    (doseq [changed [(assoc-in stored [:bindings id] selection)
                     (assoc-in stored [:bindings anchor :fn-id] (random-uuid))
                     (assoc-in stored [:bindings anchor :scope-path] [(random-uuid)])
                     (assoc-in stored [:bindings anchor :target-path] [(random-uuid)])
                     (assoc-in stored [:fns owner :constraint 2 0 4] (str (random-uuid)))
                     (update stored :bindings dissoc anchor)]]
      (is (thrown? clojure.lang.ExceptionInfo (callback-storage/expand changed))))))


(deftest compact-selectors-retain-exact-scoped-operands
  (let [owner (random-uuid)
        caller (random-uuid)
        writer (callback-map/route-writer-id caller)
        scope [(random-uuid) (random-uuid)]
        path [(random-uuid)]
        fallback-field (first path)
        carrier (migration/derived-id :callback-envelope-input owner writer)
        arg (migration/derived-id :callback-envelope-field owner writer)
        selector-type callback-map/selector-id
        selector-id (migration/derived-id :callback-envelope-lookup owner scope path)
        scoped-binding {:id selector-id :fn-id owner :scope-path scope :target-path path
                        :expression-kind "ref" :ref-fn-id selector-type :value-present false}
        operand-ids (mapv #(callback-storage/operand-id selector-id %) callback-storage/ports)
        literals [{:expression-kind "projection" :value-present false
                   :projection-scope-path [] :projection-path [arg]}
                  {:expression-kind "value" :value-present true :value (first path)}
                  {:expression-kind "value" :value-present true :value :query}
                  {:expression-kind "projection" :value-present false
                   :projection-scope-path (subvec scope 0 1) :projection-path [fallback-field]}]
        operands (mapv (fn [id port payload]
                         (merge {:id id :fn-id owner :scope-path (conj scope selector-id)
                                 :target-path [(ids/slot-id selector-type port)]}
                                payload))
                       operand-ids callback-storage/ports literals)
        row {:id owner :constraint (callback-map/declaration writer caller carrier
                                                             (conj operand-ids selector-id) {})}
        unpacked {:fns {owner row selector-type {:id selector-type :name "selector"} carrier {:id carrier :name "carrier"}}
                  :fields {arg {:id arg :name "arg"}}
                  :members {carrier [{:id (random-uuid) :fn-id carrier :slot-id arg}]}
                  :bindings {owner (conj operands scoped-binding)}}
        indexed (assoc unpacked :bindings (into {} (map (juxt :id identity)) (get-in unpacked [:bindings owner])))
        encoded (callback-storage/encode-selector indexed owner (first (callback-map/entries row)) scoped-binding)
        packed (-> unpacked
                   (assoc-in [:fns owner] (callback-map/pack row [encoded]))
                   (assoc-in [:bindings owner] [scoped-binding]))
        collect #(dissoc (view/collect-frozen owner %) :snapshot-id)]
    (is (= [(str selector-id) ["uuid" (str (first path))] ["keyword" "query"] [1 (str fallback-field)]]
           encoded))
    (let [view (assoc packed :bindings {writer {:id writer :fn-id caller :expression-kind "ref" :ref-fn-id owner}
                                        selector-id scoped-binding})
          policy (callback-storage/installed-source view owner)
          dormant (update view :bindings dissoc writer)]
      (is (= policy (callback-storage/installed-source dormant owner)))
      (is (= {:contract {} :excluded (conj (set operand-ids) selector-id)}
             (callback-map/occurrence dormant owner [owner []] {} {})))
      (doseq [changed [(assoc-in dormant [:fns caller] {:id caller})
                       (assoc-in dormant [:fns owner :constraint 1 0 1] (str (random-uuid)))]]
        (is (thrown? clojure.lang.ExceptionInfo (callback-storage/installed-source changed owner))))
      (is (= [selector-id] (:local-bindings policy)))
      (is (= [{:binding selector-id :preferred (first path) :secondary :query :fallback [1 fallback-field]}] (:selectors policy)))
      (doseq [changed [(update view :bindings dissoc selector-id)
                       (assoc-in view [:bindings writer :fn-id] (random-uuid))
                       (assoc-in view [:bindings writer :ref-fn-id] (random-uuid))
                       (assoc-in view [:fns owner :constraint 2 0 3 0] (count scope))]]
        (is (thrown? clojure.lang.ExceptionInfo (callback-storage/installed-source changed owner)))))
    (is (= (collect unpacked) (collect packed)))
    (let [catalog (stock/bind-catalog nil {:branch (random-uuid) :fn (vec (vals (:fns packed)))
                                           :slot (vec (vals (:fields packed))) :fn-slot (get-in packed [:members carrier])
                                           :input-binding [scoped-binding]})
          resolved (collect packed)]
      (is (nil? (stock/verify-authorized! catalog resolved)))
      (is (thrown? clojure.lang.ExceptionInfo
            (stock/verify-authorized! catalog (assoc-in resolved [:bindings (second operand-ids) :value] :altered))))
      (is (thrown? clojure.lang.ExceptionInfo
            (stock/verify-authorized! catalog (update resolved :bindings dissoc (last operand-ids))))))
    (check-public-selector indexed owner row scoped-binding)
    (let [sibling (update-in indexed [:bindings (last operand-ids)] assoc :projection-scope-path scope :projection-path [(random-uuid)])
          self (assoc-in sibling [:bindings (last operand-ids) :projection-path] path)]
      (check-public-selector sibling owner row scoped-binding)
      (is (nil? (callback-storage/encode-selector sibling owner (first (callback-map/entries row)) scoped-binding)))
      (is (nil? (callback-storage/encode-public-selector
                  self owner (first (callback-map/entries row)) scoped-binding
                  {:id (migration/derived-id :public-root owner scope path)
                   :fn-id owner :scope-path scope :target-path path :public-root true :public-name "query"}))))
    (check-packed-default packed owner scoped-binding fallback-field (last operand-ids))
    (is (= (collect (assoc-in unpacked [:bindings owner] []))
           (collect (assoc-in packed [:bindings owner] []))))
    (is (= :invalid-callback-envelope
           (rejection-code owner (update-in packed [:bindings owner] conj (first operands)))))
    (is (= :invalid-callback-envelope
           (rejection-code owner (assoc-in packed [:fns owner :constraint 2] [encoded encoded]))))
    (is (= :invalid-callback-envelope
           (rejection-code owner (assoc-in packed [:fns owner :constraint 2 0 3 0] (count scope)))))
    (is (nil? (callback-storage/encode-selector
                (assoc-in indexed [:bindings (last operand-ids) :description] "authored")
                owner (first (callback-map/entries row)) scoped-binding)))))
