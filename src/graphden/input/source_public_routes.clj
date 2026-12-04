(ns graphden.input.source-public-routes
  "Match original reader frames to ordinary checked addresses inside value producers."
  (:require
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.list-builder :as lists]
    [graphden.input.list-positions :as positions]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-use-paths :as paths]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as stored]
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
                  (and writers (not (contains? writers (first (:uses reader)))))
                  (contains? selected (id reader))))
            (:reads index))))


(defn- original-list-frame
  [snapshot checked at index source-prefix outer]
  (let [id (get-in checked [:scopes at :fn-id])
        root (:fn-id checked)
        candidates (filter (fn [[original-id uses stack]]
                             (and (= id original-id) (<= (count outer) (count stack))
                                  (= outer (subvec stack 0 (count outer)))
                                  (when-let [frame (paths/original-reader-context snapshot checked [root at] (subvec stack (count outer)))]
                                    (= uses (into source-prefix (:uses frame))))))
                           (:original-frames index))]
    (when-not (next candidates) (first candidates))))


(defn- list-operand
  [snapshot checked at path index source-prefix outer]
  (let [original (:graph index)
        node (get-in checked [:scopes at])
        fn-id (:fn-id node)
        signature (:signature-source node)
        base (:id (lookups/root-fn fn-id (:fn-map original) original))
        root (:root-entry signature)
        [slot] path
        [operand & more] (filter #(and (= :seq (:kind %)) (= slot (:slot-id %))) (bindings/collect-bindings fn-id original))
        native (:base-name operand)
        frame (original-list-frame snapshot checked at index source-prefix outer)]
    (when (and frame
               (uuid? base) (= base (:base-fn-id signature) (:fn-id root))
               operand (empty? more) (= path [slot] (get-in signature [:argument-paths native]))
               (= slot (ids/slot-id base native) (get-in root [:physical-abi :arguments native :field-id]))
               (= (get-in original [:slot-map slot :type-fn-id]) (get-in root [:physical-abi :arguments native :type-id])))
      {:operand operand :callbacks (subvec (nth frame 2) (count outer))})))


(defn- fragment-at
  [snapshot graph path]
  (get-in snapshot [:source-list-fragments (get-in graph [:scopes path :fn-id])]))


(defn- original-items
  [snapshot original {:keys [owner-id binding-id items] :as fragment}]
  (let [raw (get-in original [:items-by-binding binding-id])
        compiled (lists/compiler-items fragment)]
    (when (and (= (count raw) (count compiled))
               (every? (fn [[row expected item]]
                         (if-let [slot (:projection-slot-id expected)]
                           (let [marker (:value row)
                                 original-field (get-in original [:slot-map slot])
                                 type-id (:type-fn-id original-field)
                                 field (get-in snapshot [:fields slot])
                                 type (get marker :type :any)
                                 declaration (get-in original [:fn-map type-id])
                                 names (when (and (keyword? type) (= (name type) (:name declaration))
                                                  (or (not (namespace type)) (= (namespace type) (:namespace-id declaration))))
                                         {type type-id})]
                             (and (positions/marker? marker) (= owner-id (:projection-owner-id expected))
                                  (= slot (ids/slot-id owner-id (:as marker))) (= (:name original-field) (name (:as marker)))
                                  (uuid? type-id) (= type-id (:type-fn-id field) (stored/resolve-type-ref type names))
                                  (some #(= slot (:slot-id %)) (get-in original [:fn-slots-by-fn owner-id]))
                                  (= (positions/occurrence-policy marker) (positions/occurrence-policy item))
                                  (migration/same-edn? row (assoc (dissoc expected :projection-owner-id :projection-slot-id) :value marker))))
                           (migration/same-edn? row expected))) (map vector raw compiled items)))
      raw)))


(defn list-reader-address
  "Locate an original projected list occurrence at its checked V2 operand."
  [snapshot checked [root path :as scope] {:keys [fn-id slot-id list-slot-id item-owner item-id item-position]}]
  (when (and (uuid? item-id) (nat-int? item-position))
    (let [index (some-> (:source-origin-cells snapshot) deref)
          original (:graph index)
          row (get-in snapshot [:bindings item-id])
          local (:scope-path row)
          at (into path local)
          builder (get-in checked [:scopes at :fn-id])
          fragment (get-in snapshot [:source-list-fragments builder])
          origin (when (and (uuid? item-owner) (uuid? list-slot-id)) (lists/origin item-owner list-slot-id))
          [operand & more] (filter #(and (= :seq (:kind %)) (= list-slot-id (:slot-id %))) (bindings/collect-bindings fn-id original))
          item (get (:items operand) item-position)
          position (:position item)
          expected (when (and builder (nat-int? position)) (ids/slot-id builder (keyword (str "item-" position))))
          address [[root at] [expected]]]
      (when (and (:complete? index) operand (empty? more) item (= item-id (:id item))
                 (= item-owner fn-id (:fn-id row) (get-in checked [:scopes path :fn-id]))
                 (= origin (select-keys fragment (keys origin))) (= local [(:binding-id origin)])
                 (= item-id (get-in (original-items snapshot original fragment) [position :id]))
                 (= slot-id (get-in fragment [:items position :source-id]))
                 (some #{{:from [scope [list-slot-id]] :to [root at] :mode :value
                          :target-fn-id builder :binding-id (:binding-id origin)}} (:dependencies checked))
                 (= item-id (get-in checked [:scopes at :bindings address :binding-id]))
                 (= [scope [slot-id]] (get-in checked [:scopes at :bindings address :reference :source])))
        address))))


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
                   (original-items snapshot (:graph index) fragment))
          (if previous?
            (recur parent [(:tail-id previous)] (conj fragments fragment))
            {:at parent :slot [target-id] :fragments (conj fragments fragment)}))))))


(defn terminal-reader
  "Bind an ordinary [] at this invocation after replaying every original ordered item."
  [snapshot owner {:keys [graph route prefix initializer outer-callbacks]} index certify-route]
  (let [[_ {:keys [kind name required type address]}] route
        [[_ path] field] address]
    (when (and (:complete? index) (= kind :input-field) (= :tail name) (false? required) (types/list-type? type))
      (when-let [{:keys [at slot fragments]} (fragments-at snapshot graph index path field)]
        (when-let [{:keys [operand callbacks]} (list-operand snapshot graph at slot index prefix (vec outer-callbacks))]
          (when (migration/same-edn? (:items operand) (into [] (mapcat #(get-in index [:graph :items-by-binding (:binding-id %)])) fragments))
            (let [[names checked proof] (certify-route snapshot graph owner route prefix (assoc initializer ::callback-edges callbacks))
                  [scope target] (:address checked)
                  row (rows/normalize {:kind :input-binding :id (migration/derived-id :scoped-literal-read owner (second scope) (first target))
                                       :fn-id owner :org-id (get-in snapshot [:fns owner :org-id]) :scope-path (second scope) :target-path target
                                       :expression-kind "value" :value-present true :value []})]
              (merge proof {:snapshot-id (:snapshot-id snapshot) :owner-parents (get-in snapshot [:fns owner :parent-ids])
                            :public-path names :address (:address checked) :row row
                            :list-terminal (select-keys (last fragments) [:binding-id :builder-id :tail-id])}))))))))


(defn terminal-row?
  [graph {:keys [address row list-terminal]}]
  (let [[[_ path] fields] address
        {:keys [binding-id builder-id tail-id]} list-terminal
        implementation (get-in graph [:scopes path :signature-source])]
    (and list-terminal (uuid? builder-id) (uuid? binding-id) (uuid? tail-id)
         (= builder-id (get-in graph [:scopes path :fn-id]) (:base-fn-id implementation) (get-in implementation [:root-entry :fn-id]))
         (uuid? (get-in implementation [:generated-list :owner-id]))
         (= [tail-id] (get-in implementation [:argument-paths :tail])) (= tail-id (ids/slot-id builder-id :tail))
         (= binding-id (peek path))
         (= [tail-id] fields (:target-path row))
         (= address [[(:fn-id row) (:scope-path row)] (:target-path row)])
         (= (:id row) (migration/derived-id :scoped-literal-read (:fn-id row) path tail-id))
         (= "value" (:expression-kind row)) (true? (:value-present row)) (= [] (:value row)))))
