(ns graphden.input.source-allocated-callbacks
  "Original lexical allocation of typed callback values. All receipts are
   offline source evidence. Emitted declarations contain ordinary projections."
  (:require
    [graphden.input.captures :as captures]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-public-routes :as public-routes]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.source-use-paths :as use-paths]
    [graphden.input.variables :as variables]
    [graphden.types.core :as types]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.reference :as reference]))


(defn- rebase-address
  [owner allocation [[_ uses] path]]
  [[owner (into [allocation] uses)] path])


(defn- nested-source
  [graph captured target-site]
  (let [{:keys [target parameter]} target-site
        sites (:call-sites captured)]
    (if (= 1 (get (frequencies sites) target-site))
      {:site target-site}
      (let [projection (reads/binding-at graph target)
            {:keys [source mode]} (:reference projection)
            origin (:origin-fn-id projection) [source-scope source-path] source
            site {:target source :parameter parameter :value-path []}
            parent (when (seq (second source-scope)) (pop (second source-scope)))
            relative (when (and (vector? parent) (<= (count parent) (count (second (first target))))
                                (= parent (subvec (second (first target)) 0 (count parent))))
                       (subvec (second (first target)) (count parent)))]
        (when (and relative (uuid? origin) (= :projection mode)
                   (some #{origin} (get-in graph [:scopes parent :declaration-order]))
                   (= (:binding-id projection) (migration/derived-id :forwarded-field origin relative (first (second target))))
                   (= {:kind :projection :scope source-scope :path source-path} (:expression projection))
                   (= 1 (get (frequencies sites) site)))
          {:site site :projection {:target target :source source :id (:binding-id projection) :origin origin}})))))


(defn- nested-call-site
  [snapshot graph owner initializer reader origin route profiles]
  (let [[parent slot target binding] (:edge origin)
        callbacks (:callbacks origin)
        outer (get-in initializer [:row :id])
        [scope field :as address] (:address route)
        path (second scope)
        target-site {:target address :parameter (:parameter origin) :value-path []}
        [hit & more] (keep (fn [{:keys [from to mode binding-id target-fn-id]}]
                             (let [[root child-path] to
                                   parent-use (pop child-path)
                                   frame (when (and (seq callbacks) (= :graph-callable mode) (= binding binding-id) (= target target-fn-id)
                                                    (<= (count child-path) (count path)) (= child-path (subvec path 0 (count child-path))))
                                           (use-paths/original-reader-context snapshot graph [root parent-use] (subvec callbacks 1)))]
                               (when (and frame (= parent (get-in graph [:scopes parent-use :fn-id])) (= from [[root parent-use] [slot]])
                                          (= (into [outer] (:uses frame)) (:uses origin)) (= target (get-in graph [:scopes child-path :fn-id])))
                                 (when-let [source (nested-source graph (get-in graph [:closures from]) target-site)]
                                   (assoc source :from (rebase-address owner outer from))))))
                           (:dependencies graph))]
    (when (and hit (empty? more) (seq callbacks) (= field [(:slot-id reader)])
               (every? #(= origin (get (:origins %) reader)) profiles))
      (let [move (partial rebase-address owner outer)]
        (cond-> {:binding-id binding :target-fn-id target :from (:from hit) :site (update (:site hit) :target move)}
          (:projection hit) (assoc :projection (-> (:projection hit) (update :target move) (update :source move))))))))


(defn- retained-nested-call?
  [graph {:keys [binding-id target-fn-id from site projection]}]
  (let [binding (reads/binding-at graph from)
        closure (get-in graph [:closures from])
        projected (when projection (reads/binding-at graph (:target projection)))
        [scope path] (:source projection)]
    (and (= binding-id (:binding-id binding)) (= :graph-callable (get-in binding [:reference :mode]))
         (= {:kind :ref :fn-id target-fn-id} (:expression binding))
         (= 1 (get (frequencies (:call-sites closure)) site))
         (or (nil? projection)
             (and (= (:id projection) (:binding-id projected)) (= (:origin projection) (:origin-fn-id projected))
                  (= (:target site) (:source projection) (get-in projected [:reference :source]))
                  (= :projection (get-in projected [:reference :mode]))
                  (= {:kind :projection :scope scope :path path} (:expression projected)))))))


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
        boundary-at (memoize (fn [prefix callbacks]
                               (use-paths/original-reader-context snapshot producer [target prefix] callbacks)))
        readers-at (fn [[[graph-id prefix] fields]]
                     (filter
                       (fn [{:keys [reader]}]
                         (let [{:keys [uses callbacks slot-id fn-id]} reader]
                           (and (= target graph-id)
                                (= fn-id (get-in producer [:scopes prefix :fn-id]))
                                (= fields [slot-id]) (= edge (first callbacks))
                                (when-let [boundary (boundary-at prefix (subvec callbacks 1))]
                                  (= (subvec uses 1) (:uses boundary))))))
                       old-reads))
        sources (fn [reader]
                  (filter #(some (fn [r] (= reader (dissoc r :required))) (:readers %)) receipts))
        field-routes (filter #(= :input-field (:kind (val %))) (get-in producer [:public-input :routes]))
        public-addresses (into #{} (map (comp :address val)) field-routes)
        scopes-by-fn (group-by (comp :fn-id val) (:scopes producer))
        ;; Start at the original read. Its positional V2 site normally disappears
        ;; from the public surface, including when a forged closure drops the site.
        nested (for [{:keys [reader origin] :as original} old-reads
                     :when (and (= :positional (:kind origin)) (not= edge (:edge origin)))]
                 (let [field (:slot-id reader)
                       [address & other] (keep (fn [[path node]]
                                                 (let [at [[target path] [field]]]
                                                   (when (and (descriptor/find-node (:declared-contract node) [field])
                                                              (some #{original} (readers-at at)))
                                                     at))) (get scopes-by-fn (:fn-id reader)))]
                   (when (and address (empty? other)) address)))
        inner-routes (for [at (set nested) :when (and at (not (public-addresses at)))]
                       [nil {:kind :input-field :address at :origin-field-id (first (second at))}])
        proposed
        (mapv
          (fn [[_ route :as original-route]]
            (let [[[_ prefix] fields] (:address route)
                  [old & more] (readers-at (:address route))
                  {:keys [reader origin]} old
                  [receipt & duplicate] (sources reader)
                  public (get-in before [:public-input :routes [(:field receipt)]])
                  [[_ src-use] src-path] (:address public)
                  address [[owner (into [id] prefix)] fields]]
              (if (nil? old)
                (when-let [terminal (public-routes/terminal-reader snapshot owner {:graph producer :route original-route
                                                                                   :prefix [id] :initializer initializer :outer-callbacks [edge]}
                                                                   index certify-route)]
                  {:reader terminal})
                (when (and (empty? more) (= :input-field (:kind route)) (= fields [(:origin-field-id route)]))
                  (case (:kind origin)
                    :positional
                    (when (nil? receipt)
                      (if (= edge (:edge origin))
                        (when (and (= [] (:uses origin)) (= (:parameter origin) (get (:positional callable) (first fields)))
                                   (every? #(= origin (get (:origins %) reader)) profiles))
                          {:site {:target address :parameter (:parameter origin) :value-path []}})
                        (when-let [site (nested-call-site snapshot producer owner initializer reader origin route profiles)]
                          {:nested-site site})))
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
                    nil)))))
          (concat field-routes inner-routes))]
    (when (and (every? some? nested)
               (= (set (:parameters callable)) (set (map (comp :parameter :site) (filter :site proposed))))
               (every? some? proposed))
      {:binding-id id :type-id (:type-id callable) :address [[owner []] (:target-path row)]
       :call-sites (mapv :site (filter :site proposed))
       :nested-sites (into [] (keep :nested-site) proposed)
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
  [graph bindings {:keys [address binding-id type-id parameters call-sites writer-reads nested-sites]}]
  (let [closure (get-in graph [:closures address])]
    (and (uuid? type-id) (= type-id (:type-id (descriptor/find-node (get-in graph [:scopes [] :declared-contract]) (second address))))
         (= binding-id (:binding-id (get bindings address)))
         (= parameters (:parameters closure))
         (= (frequencies call-sites) (frequencies (:call-sites closure)))
         (every? (partial retained-nested-call? graph) nested-sites)
         (every? (fn [{:keys [address binding-id]}]
                   (let [projection (get bindings address)
                         source (get-in projection [:reference :source])]
                     (and (= :projection (get-in projection [:reference :mode]))
                          (= [(:fn-id graph) []] (first source))
                          (= binding-id (:binding-id (get bindings source)))))) writer-reads)
         (empty? (:captures closure)) (empty? (:external-captures closure)))))


(defn generic-carrier?
  [row {:keys [type type-id] :as callable}]
  (and (uuid? type-id) (= row (:row callable))
       (types/fn-type? type) (types/type-any? types/type-var? type)))


(defn- native-alias-reader?
  [before after address certificate]
  (let [[scope [slot]] address
        original (:original-reader certificate)
        old (reads/binding-at before address)
        projected (reads/binding-at after address)
        from (:address certificate)]
    (and (= [slot] (second address)) (contains? (::native-slots certificate) slot)
         (= (:fn-id original) (get-in after [:scopes (second scope) :fn-id]))
         (= from [scope [(:slot-id original)]] (get-in old [:reference :source]) (get-in projected [:reference :source]))
         (uuid? (:binding-id old)) (= (:binding-id old) (:binding-id projected))
         (= (:origin-fn-id old) (:origin-fn-id projected))
         (= :projection (get-in old [:reference :mode]) (get-in projected [:reference :mode]))
         (= {:kind :projection :scope scope :path (second from)} (:expression old) (:expression projected)))))


(defn retained-read?
  "Match an original generic callback read to its checked projection. The
   ordinary checker either retains the specialized field-read or proves the
   binding statically. Repeated binders share the same substitution."
  [before after certificates callables {:keys [address scope path expected-type] :as prior} replacement]
  (let [reader (reads/binding-at after address)
        certificate (or (certificates address) (certificates (get-in reader [:reference :source])))
        projected (reads/binding-at after (:address certificate))
        writer (::reads/owner-writer certificate)
        callable (get callables (:id writer))
        allocation [[(:fn-id after) []] (:target-path writer)]
        binding (reads/binding-at after allocation)
        native (get-in before [:scopes (second scope)])
        installed (get-in after [:scopes (second scope)])
        declaration (descriptor/find-node (:declared-contract native) path)
        actual (get-in binding [:reference :callable-type])
        resolved (:expected-type reader)
        closure (get-in after [:closures allocation])
        target (get-in after [:scopes [(:id writer)]])
        parameters (:parameters closure)
        positional-unary? (and (= (:fn-id target) (get-in callable [:row :ref-fn-id]))
                               (= parameters (:parameters callable) (mapv keyword (get-in target [:signature :lambda-params])))
                               (captures/direct-unary-sites? parameters (:call-sites closure)))
        proof (get-in after [:proofs address :status])]
    (and callable (some? declaration) (= declaration (descriptor/find-node (:declared-contract installed) path))
         (= (:fn-id native) (:fn-id installed)) (= (:signature-source native) (:signature-source installed))
         (reads/field-read? prior) (types/fn-type? expected-type)
         (or (= address (:address certificate)) (and replacement (native-alias-reader? before after address certificate)))
         (= (get-in certificate [:row :id]) (:binding-id projected))
         (= (:id writer) (:binding-id binding) (get-in callable [:row :id]))
         (= {:kind :ref :fn-id (get-in callable [:row :ref-fn-id])} (:expression binding))
         (= :graph-callable (get-in binding [:reference :mode])) (true? (get-in binding [:reference :capture-resolved?]))
         (= actual (:callable-type closure))
         (= :projection (get-in reader [:reference :mode]))
         (= :projection (get-in projected [:reference :mode]))
         (= allocation (get-in projected [:reference :source]))
         (types/type-any? types/type-var? expected-type)
         (apply = (map variables/canonical-value-binders
                       [(shapes/normalise-fn-type (:type callable)) (:dispatch-type binding) expected-type]))
         (= expected-type (:dispatch-type reader))
         (= resolved (get-in reader [:reference :actual-type]) (types/resolve (:substitution after) expected-type)
            (types/resolve (:substitution after) (:dispatch-type binding)))
         (reference/checked-closure-subtype? actual resolved positional-unary?)
         (if replacement
           (= (assoc prior :expected-type resolved) replacement)
           (and (= :checked proof) (empty? (:additional-types prior)))))))
