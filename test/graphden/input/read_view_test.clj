(ns ^:serial graphden.input.read-view-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.callback-storage :as callback-storage]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.snapshot-batch :as batch]
    [graphden.input.stock-source :as stock]
    [graphden.packages.records.ids :as ids]
    [graphden.storage.remote.core :as remote]))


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
        writer (random-uuid)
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
                       (assoc-in dormant [:fns owner :constraint 1 0 0] (str (random-uuid)))
                       (assoc-in dormant [:members carrier 0 :slot-id] (random-uuid))
                       (assoc-in view [:fns owner :constraint 1 0 1] (str (random-uuid)))]]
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


(deftest callback-forwarding-is-local-to-the-exact-binding
  (let [[parent edge target owner fn-id field source via slot old-id] (repeatedly 10 random-uuid)
        carrier (migration/derived-id :callback-envelope-input owner edge)
        reader-id (migration/derived-id :callback-envelope-lookup owner [via] [field])
        route {:id edge :fn-id parent :expression-kind "ref" :ref-fn-id owner
               :target-path [target] :scope-path [] :value-present false}
        reader {:id reader-id :fn-id owner :scope-path [via] :target-path [field]
                :expression-kind "ref" :ref-fn-id callback-map/selector-id :value-present false}
        previous {:id old-id :fn-id fn-id :scope-path [] :target-path [field]
                  :expression-kind "projection" :projection-scope-path [] :projection-path [source] :value-present false}
        ctx {:fns {owner {:constraint (callback-map/declaration edge parent carrier [reader-id] {reader-id old-id})}}
             :bindings {edge route reader-id reader old-id previous}}
        active (assoc reader :origin-fn-id owner :origin-use-path [edge] :scope-path [])
        inherited (assoc previous :origin-fn-id fn-id :origin-use-path [edge via])
        pair [active inherited]
        apply-rows #(callback-map/with-forwarding %1 [parent [edge via]] %2)]
    (is (= [active] (apply-rows ctx pair)))
    (doseq [changed [(assoc-in ctx [:bindings edge :fn-id] (random-uuid))
                     (assoc-in ctx [:bindings edge :ref-fn-id] (random-uuid))
                     (assoc-in ctx [:bindings reader-id :scope-path] [slot])
                     (assoc-in ctx [:bindings old-id :target-path] [slot])
                     (assoc-in ctx [:bindings old-id :projection-path] [slot])
                     (update ctx :bindings dissoc edge)]]
      (is (= pair (apply-rows changed pair))))
    (let [fallback (random-uuid)
          default {:id (random-uuid) :fn-id owner :scope-path [via] :target-path [field]
                   :projection-path [fallback] :projection-scope-path [] :value-present false}
          relay (assoc default :id (random-uuid) :target-path [slot] :expression-kind "projection")
          local (assoc default :origin-use-path [edge] :origin-fn-id owner :scope-path [])
          inputs (conj pair local)
          context (-> ctx
                      (assoc-in [:fields slot :source-slot-id] source)
                      (update :bindings assoc (:id default) default (:id relay) relay)
                      callback-map/with-receipt-index)]
      (is (= [active] (apply-rows context inputs)))
      (doseq [changed [(update context :bindings dissoc (:id relay))
                       (assoc-in context [:bindings (:id relay) :projection-path] [slot])
                       (assoc-in context [:fields slot :source-slot-id] field)]]
        (is (= [active local] (apply-rows changed inputs)))))
    (let [extra (conj pair (assoc inherited :id (random-uuid)))]
      (is (= extra (apply-rows ctx extra))))))


(deftest historical-candidates-and-live-relations-have-independent-bounds
  (let [scope (Object.)
        seen (atom [])
        read! (fn [_ entity _ candidates actual-scope]
                (is (identical? scope actual-scope))
                (swap! seen conj [entity candidates])
                ;; Three identities scanned, only one visible on this branch.
                [[{:id (random-uuid)}] (- candidates 3)])
        frontier (fn [candidates relations]
                   (try
                     (subvec (#'view/read-frontier nil #{} #{} candidates relations scope) 2)
                     (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))]
    (with-redefs-fn {#'view/owned-rows read!}
      (fn []
        (is (= [6 2] (frontier 12 4)))
        (is (= [[:fn-slot 12] [:input-binding 9]] @seen))
        (is (= [0 0] (frontier 6 2)))
        (is (= :stored-input-function-limit (frontier 5 2)))
        (is (= :stored-input-function-limit (frontier 6 1)))))))


(deftest interface-access-verifies-type-structure-before-following-edges
  (let [id (random-uuid)
        field (random-uuid)
        row {:id id :name "result"}
        slot {:id field :name "value" :type-fn-id (random-uuid) :required true}
        link {:id (random-uuid) :fn-id id :slot-id field :position 0}
        contract {:fn row :slots [slot] :fn-slots [link]}
        policy (constantly {:type-contract contract})
        verify (fn [owner slots members bindings]
                 (let [{:keys [contracts fns]} (#'view/authorize-rows nil policy {id owner} true)]
                   (#'view/check-type-contracts! contracts fns members slots bindings)))]
    (is (nil? (verify row {field slot} [link] [])))
    (doseq [[owner fields members bindings]
            [[(assoc row :input-type-fn-id (random-uuid)) {field slot} [link] []]
             [(assoc row :parent-ids [(random-uuid)]) {field slot} [link] []]
             [row {field (assoc slot :type-fn-id (random-uuid))} [link] []]
             [row {field slot} [(assoc link :position 1)] []]
             [row {field slot} [link] [{:fn-id id :value-present true}]]]]
      (is (thrown? clojure.lang.ExceptionInfo (verify owner fields members bindings))))
    (is (thrown? clojure.lang.ExceptionInfo (#'view/authorized-source nil policy {id row})))))


(deftest installed-aliases-require-empty-authorized-local-bodies
  (let [a (random-uuid)
        b (random-uuid)
        declarations {:fn [{:id a :parent-ids [(random-uuid)]} {:id b :parent-ids [a]}]}
        empty-local? #(view/empty-owners? (remote/from-bundle %) [a b] (constantly nil))]
    (is (true? (empty-local? declarations)))
    (doseq [relation [:input-binding :fn-slot]]
      (is (false? (empty-local? (assoc declarations relation [{:id (random-uuid) :fn-id b}])))))
    (is (thrown? clojure.lang.ExceptionInfo
          (view/empty-owners? (remote/from-bundle declarations) [a b] #(when (= b (:id %)) :interface))))))


(deftest sibling-mounts-share-reads-but-recheck-every-owner
  (let [roots (vec (repeatedly 20 random-uuid))
        storage (remote/from-bundle {:fn (mapv #(hash-map :id %) roots)})
        read! batch/read-through
        reads (atom [])
        checked (atom [])
        authorize! (fn [row] (swap! checked conj (:id row)) nil)]
    (with-redefs [batch/read-through
                  (fn [scope store kind ids field fetch]
                    (read! scope store kind ids field
                           (fn [missing]
                             (swap! reads conj [kind (set missing)])
                             (fetch missing))))]
      (view/with-application-reads storage authorize!
                                   (fn [store policy]
                                     (view/prefetch-mounts! store roots policy)
                                     (is (= [[:fn (set roots)] [:fn-slot (set roots)]] @reads))
                                     (reset! checked [])
                                     (doseq [root roots]
                                       (is (= #{root} (set (keys (:fns (view/collect store root policy)))))))
                                     (is (= roots @checked))
                                     (is (= 2 (count @reads))))))))


(deftest sibling-prefetch-never-suppresses-authorization-errors
  (let [roots (vec (repeatedly 2 random-uuid))
        storage (remote/from-bundle {:fn (mapv #(hash-map :id %) roots)})
        deny! (fn [_] (throw (ex-info "Denied" {:type :forbidden})))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Denied"
          (view/with-application-reads storage deny!
                                       #(view/prefetch-mounts! %1 roots %2))))))


(deftest prefetch-budget-fallback-preserves-individual-limits
  (let [roots (vec (repeatedly 2 random-uuid))
        storage (remote/from-bundle {:fn (mapv #(hash-map :id %) roots)})
        read! batch/read-through]
    (with-redefs [batch/read-through
                  (fn [scope store kind ids field fetch]
                    (when (and (= :fn-slot kind) (some #{(last roots)} ids))
                      (throw (ex-info "Limit" {:type :storage-error/candidate-limit})))
                    (read! scope store kind ids field fetch))]
      (view/with-application-reads storage (constantly nil)
                                   (fn [store policy]
                                     (view/prefetch-mounts! store roots policy)
                                     (is (contains? (:fns (view/collect store (first roots) policy)) (first roots)))
                                     (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Limit"
                                           (view/collect store (last roots) policy))))))))
