(ns graphden.input.source-public-routes
  "Match original reader frames to ordinary checked addresses inside value producers."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.list-builder :as lists]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-use-paths :as paths]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn original-route?
  "Match the actual nominal reader and original physical slot across verified use edges."
  [snapshot {:keys [graph route prefix]} {:keys [slot-id uses callbacks fn-id]}]
  (let [[scope fields] (:address (val route))]
    (and (= fields [slot-id]) (= fn-id (get-in graph [:scopes (second scope) :fn-id]))
         (when-let [frame (paths/original-reader-context snapshot graph scope (vec callbacks))]
           (= uses (into prefix (:uses frame)))))))


(defn covered-public-reads?
  "Every absent original cell reached inside a writer and exposed by its
   public surface needs a receipt for that exact physical read."
  [index names writers receipts]
  (let [id #(select-keys % [:fn-id :slot-id :uses :name :callbacks])
        selected (into #{} (comp (mapcat :readers) (map id)) receipts)]
    (every? (fn [{:keys [reader origin]}]
              (or (not= :absent (:kind origin))
                  (not (contains? names (:name reader)))
                  (not (contains? writers (first (:uses reader))))
                  (contains? selected (id reader))))
            (:reads index))))


(defn- list-operand
  [snapshot checked at path index source-prefix]
  (let [original (:graph index)
        node (get-in checked [:scopes at])
        fn-id (:fn-id node)
        signature (:signature-source node)
        base (:id (lookups/root-fn fn-id (:fn-map original) original))
        root (:root-entry signature)
        [slot] path
        [operand & more] (filter #(and (= :seq (:kind %)) (= slot (:slot-id %))) (bindings/collect-bindings fn-id original))
        native (:base-name operand)
        frame (paths/original-reader-context snapshot checked [(:fn-id checked) at] [])]
    (when (and frame (contains? (:original-frames index) [fn-id (into source-prefix (:uses frame)) []])
               (uuid? base) (= base (:base-fn-id signature) (:fn-id root))
               operand (empty? more) (= path [slot] (get-in signature [:argument-paths native]))
               (= slot (ids/slot-id base native) (get-in root [:physical-abi :arguments native :field-id]))
               (= (get-in original [:slot-map slot :type-fn-id]) (get-in root [:physical-abi :arguments native :type-id])))
      operand)))


(defn- fragment-at
  [snapshot graph path]
  (get-in snapshot [:source-list-fragments (get-in graph [:scopes path :fn-id])]))


(defn- fragments-at
  [snapshot checked index path field]
  (loop [at path target field fragments ()]
    (when (seq at)
      (let [{:keys [builder-id tail-id owner-id target-id binding-id tail] :as fragment} (fragment-at snapshot checked at)
            implementation (get-in checked [:scopes at :signature-source])
            link (get-in snapshot [:bindings binding-id])
            parent (pop at)
            previous (fragment-at snapshot checked parent)
            previous? (= target-id (:target-id previous))
            from [[(:fn-id checked) parent] (:target-path link)]
            raw (get-in index [:graph :binding-by-fn-slot [owner-id target-id]])]
        (when (and fragment (= :open tail) (= [tail-id] target (get-in implementation [:argument-paths :tail]))
                   (= builder-id (:base-fn-id implementation)) (= owner-id (get-in implementation [:generated-list :owner-id]))
                   (= (lists/origin owner-id target-id) (select-keys fragment [:owner-id :target-id :binding-id :builder-id :tail-id]))
                   (= binding-id (peek at) (:id raw) (:id link))
                   (= [owner-id target-id] ((juxt :fn-id :slot-id) raw))
                   (true? (:list-append raw)) (not (:list-closed raw)) (not (:value-present raw))
                   (nil? (:ref-fn-id raw)) (nil? (:resolver-fn-id raw))
                   (= "ref" (:expression-kind link)) (= owner-id (:fn-id link)) (= builder-id (:ref-fn-id link))
                   (= [(if previous? (:tail-id previous) target-id)] (:target-path link))
                   (some #(= {:from from :to [(:fn-id checked) at] :binding-id binding-id :target-fn-id builder-id :mode :value} %)
                         (:dependencies checked))
                   (migration/same-edn? (lists/compiler-items fragment) (get-in index [:graph :items-by-binding binding-id])))
          (if previous?
            (recur parent [(:tail-id previous)] (conj fragments fragment))
            {:at parent :slot [target-id] :fragments (conj fragments fragment)}))))))


(defn terminal-reader
  "Bind an ordinary [] at this invocation after replaying every original ordered item."
  [snapshot owner {:keys [graph route prefix initializer]} index certify-route]
  (let [[_ {:keys [kind name required type address]}] route
        [[_ path] field] address]
    (when (and initializer (:complete? index) (= kind :input-field) (= :tail name) (false? required) (types/list-type? type))
      (when-let [{:keys [at slot fragments]} (fragments-at snapshot graph index path field)]
        (when-let [operand (list-operand snapshot graph at slot index prefix)]
          (when (migration/same-edn? (:items operand) (into [] (mapcat lists/compiler-items) fragments))
            (let [[names checked proof] (certify-route snapshot graph owner route prefix initializer)
                  [scope target] (:address checked)
                  row (rows/normalize {:kind :input-binding :id (migration/derived-id :scoped-literal-read owner (second scope) (first target))
                                       :fn-id owner :org-id (get-in snapshot [:fns owner :org-id]) :scope-path (second scope) :target-path target
                                       :expression-kind "value" :value-present true :value []})]
              (merge proof {:snapshot-id (:snapshot-id snapshot) :owner-parents (get-in snapshot [:fns owner :parent-ids])
                            :public-path names :address (:address checked) :row row
                            :list-terminal (select-keys (last fragments) [:binding-id :builder-id :tail-id])}))))))))
