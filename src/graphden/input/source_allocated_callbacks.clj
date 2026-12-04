(ns graphden.input.source-allocated-callbacks
  "Original lexical allocation of typed callback values. All receipts are
   offline source evidence. Emitted declarations contain ordinary projections."
  (:require
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-use-paths :as use-paths]))


(defn inputs
  "Match every remaining formal of an independently checked target against
   the original callback invocation. Supplied public cells are projected from
   their existing physical owner port. Positional inputs stay call-site reads."
  [snapshot owner index profiles before producer initializer certify-route]
  (let [{:keys [row callable]} initializer
        id (:id row)
        edge [owner (:slot-id (:row callable)) (:ref-fn-id row) id]
        target (:ref-fn-id row)
        names @(:source-public-input-names snapshot)
        receipts (keep (:source-public-input-readers snapshot) names)
        old-reads (filter #(= id (first (get-in % [:reader :uses]))) (:reads index))
        sources (fn [reader]
                  (filter #(some (fn [r] (= reader (dissoc r :required))) (:readers %)) receipts))
        proposed
        (mapv
          (fn [[_ route :as original-route]]
            (let [[[graph-id prefix] fields] (:address route)
                  [old & more] (filter
                                 (fn [{:keys [reader]}]
                                   (let [{:keys [uses callbacks slot-id fn-id]} reader
                                         boundary (when (= edge (first callbacks))
                                                    (use-paths/original-reader-context snapshot producer [target prefix] (subvec callbacks 1)))]
                                     (and (= target graph-id)
                                          (= fn-id (get-in producer [:scopes prefix :fn-id]))
                                          (= fields [slot-id]) boundary
                                          (= (subvec uses 1) (:uses boundary)))))
                                 old-reads)
                  {:keys [reader origin]} old
                  [receipt & duplicate] (sources reader)
                  public (get-in before [:public-input :routes [(:field receipt)]])
                  [[_ src-use] src-path] (:address public)
                  address [[owner (into [id] prefix)] fields]]
              (when (and reader (empty? more) (= :input-field (:kind route)) (= fields [(:origin-field-id route)]))
                (case (:kind origin)
                  :positional
                  (when (and (= edge (:edge origin)) (= [] (:uses origin)) (= (:parameter origin) (get (:positional callable) (first fields)))
                             (nil? receipt)
                             (every? #(= origin (get (:origins %) reader)) profiles))
                    {:site {:target address :parameter (:parameter origin) :value-path []}})
                  :writer
                  (when (and (= owner (:fn-id origin)) (= [] (:uses origin) (:callbacks origin))
                             (uuid? (:binding-id origin)) (nil? receipt)
                             (every? #(= origin (get (:origins %) reader)) profiles))
                    {:writer-read {:binding-id (:binding-id origin) :address address}})
                  :absent
                  (when (and receipt (empty? duplicate) (= :input-field (:kind public)) (= [] src-use)
                             (= (:completion-type public) (:completion-type route) (:type receipt))
                             (= (:required public) (:required route))
                             (= src-path [(:origin-field-id public)])
                             (every? (fn [node] (and node (not-any? #(contains? node %) [:default :default-source])))
                                     [(descriptor/find-node (get-in producer [:scopes prefix :configured-contract]) fields)
                                      (descriptor/find-node (get-in before [:scopes [] :configured-contract]) src-path)])
                             (let [source-reader {:fn-id owner :uses [] :callbacks [] :slot-id (first src-path) :name (:name public)}]
                               (every? (fn [{:keys [entry supplied origins]}]
                                         (let [left (origins source-reader) right (origins reader)
                                               expected (if (supplied (:field receipt))
                                                          {:kind :supplied :field (:field receipt)} {:kind :absent})]
                                           (and left (= left right)
                                                (or (not= entry [owner []]) (= left expected))))) profiles)))
                    (let [[names _ certificate] (certify-route snapshot producer owner original-route [id] initializer)
                          scope-path (second (first address))
                          row (rows/normalize {:kind :input-binding :fn-id owner :org-id (get-in snapshot [:fns owner :org-id])
                                               :id (migration/derived-id :forwarded-field owner scope-path (first fields))
                                               :scope-path scope-path :target-path fields :expression-kind "projection"
                                               :value-present false :projection-scope-path [] :projection-path src-path})]
                      {:reader (merge certificate
                                      {:snapshot-id (:snapshot-id snapshot) :source-path [:args (:source-field initializer)]
                                       :owner-parents (get-in snapshot [:fns owner :parent-ids])
                                       :public-path names :source-names [(:field receipt)] :address address
                                       :nested-reader? true :original-reader reader :row row})}))
                  nil))))
          (filter #(= :input-field (:kind (val %))) (get-in producer [:public-input :routes])))]
    (when (and (= (set (:parameters callable)) (set (map (comp :parameter :site) (filter :site proposed))))
               (every? some? proposed))
      {:binding-id id :address [[owner []] (:target-path row)]
       :call-sites (mapv :site (filter :site proposed))
       :writer-reads (mapv :writer-read (filter :writer-read proposed))
       :parameters (:parameters callable) :readers (mapv :reader (filter :reader proposed))})))


(defn writer-coverage?
  [snapshot cells callables profiles]
  (and (seq profiles)
       (every? (fn [{:keys [origin readers]}]
                 (let [callable (callables (:binding-id origin))]
                   (and (or (nil? callable)
                            (and (seq readers)
                                 (every? #(= callable (:callable ((:source-allocation-read snapshot) (:row callable) %))) readers)))
                        (every? (fn [{:keys [origins]}]
                                  (= readers (into #{} (keep (fn [[reader source]] (when (= origin source) reader))) origins)))
                                profiles))))
               cells)))


(defn retained?
  [graph bindings {:keys [address binding-id parameters call-sites writer-reads]}]
  (let [closure (get-in graph [:closures address])]
    (and (= binding-id (:binding-id (get bindings address)))
         (= parameters (:parameters closure))
         (= (frequencies call-sites) (frequencies (:call-sites closure)))
         (every? (fn [{:keys [address binding-id]}]
                   (let [projection (get bindings address)
                         source (get-in projection [:reference :source])]
                     (and (= :projection (get-in projection [:reference :mode]))
                          (= [(:fn-id graph) []] (first source))
                          (= binding-id (:binding-id (get bindings source)))))) writer-reads)
         (empty? (:captures closure)) (empty? (:external-captures closure)))))
