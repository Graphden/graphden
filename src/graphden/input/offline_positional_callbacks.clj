(ns graphden.input.offline-positional-callbacks
  "Replay all residual ports of a proved archived unary callback argument."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.offline-html-page :as projections]
    [graphden.input.offline-lexical-callbacks :as lexical]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(defn- index-rows
  [rows]
  (into {} (map (juxt :id identity)) rows))


(defn- frozen-index
  [snapshot]
  {:fns (index-rows (:fn snapshot)) :fields (index-rows (:slot snapshot))
   :members (group-by :fn-id (:fn-slot snapshot))
   :bindings (group-by :fn-id (:input-binding snapshot))})


(defn- original-ports
  [graph owner writer]
  (let [[edge & others] (filter #(= writer (::bindings/origin (meta %))) (bindings/collect-bindings owner graph))]
    (when (and edge (empty? others) (= :ref (:kind edge)) (:is-fn edge) (not (:produces-callable? edge)))
      (when-let [{:keys [parameter readers positional]} (routes/callback-parameter-readers graph owner edge)]
        (when (and (every? #(or (= parameter (:name %)) (= parameter (positional (:slot-id %)))) readers)
                   (every? #(and (nil? (:item-id %)) (vector? (:uses %)) (vector? (:callbacks %))) readers))
          {:parameter parameter
           :readers (into #{} (map (fn [{:keys [slot-id] :as reader}]
                                     (let [source (get-in graph [:slot-map slot-id :source-slot-id])
                                           native (routes/native-reader-slots graph reader)]
                                       {:reader reader :primary? (= parameter (positional slot-id))
                                        :ports (cond-> #{slot-id} (native source) (conj source))})))
                          readers)})))))


(defn- scoped-reader
  [analysis edges list-uses [root prefix] {:keys [reader ports]} fields]
  (let [{:keys [fn-id uses callbacks]} reader
        [relative] (scoped/replay-address list-uses [uses []])
        path (into prefix relative)]
    (when (and (= fn-id (get-in analysis [:scopes path :fn-id]))
               (every? (fn [[_ _ target bid]]
                         (some #(edges [bid target [root (subvec path 0 %)]])
                               (range (inc (count prefix)) (inc (count path)))))
                       callbacks))
      (into #{}
            (mapcat (fn [port]
                      (let [address [[root path] [port]]
                            node (get-in analysis [:scopes path :bindings address])
                            [[source-root source-scope] source-path :as source] (get-in node [:reference :source])]
                        (if (and (= :projection (get-in node [:expression :kind]))
                                 (= root source-root) (= 1 (count source-path))
                                 (or (= [port] source-path)
                                     (= port (get-in fields [(first source-path) :source-slot-id])))
                                 (<= (count prefix) (count source-scope) (dec (count path)))
                                 (= source-scope (subvec path 0 (count source-scope))))
                          [address source]
                          [address]))))
            ports))))


(defn- projection
  [{:keys [id fn-id]} [_ prefix] [scope fields] [[_ path] target]]
  (let [local-path (subvec path (count prefix))]
    {:id (migration/derived-id :archived-unary-parameter id local-path target)
     :fn-id fn-id :scope-path local-path :target-path target :expression-kind "projection"
     :projection-scope-path (subvec (second scope) (count prefix)) :projection-path fields
     :value-present false}))


(defn- record-port
  "Recover a whole record address only when the callback routes cover exactly
   its declared direct leaves and keep their original names."
  [analysis sites]
  (when (and (seq sites) (every? #(= 2 (count (second (:target %)))) sites)
             (every? #(seq (:value-path %)) sites))
    (let [[[owner scope :as frame] [field]] (:target (first sites))
          port [frame [field]]
          value-parent (pop (:value-path (first sites)))
          record (descriptor/find-node (get-in analysis [:scopes scope :configured-contract]) [field])
          children (:fields record)
          routes (set (map (juxt :target :value-path) sites))
          expected (into #{} (map (fn [{:keys [id name]}] [[frame [field id]] (conj value-parent name)])) children)]
      (when (and (= owner (:fn-id analysis)) (uuid? field)
                 (seq children) (not-any? :fields children)
                 (= routes expected) (= (count routes) (count sites) (count children)))
        {:address port :type (:type record) :type-id (:type-id record)}))))


(defn- parameter-layout
  [analysis {:keys [parameters call-sites external-captures]}]
  (when (and (= 1 (count parameters)) (seq call-sites) (seq external-captures)
             (every? #(= parameters [(:parameter %)]) call-sites))
    (let [[site & sites] call-sites
          external-targets (set (map :target external-captures))]
      (if (and (empty? sites) (= [] (:value-path site)))
        ;; A scalar argument can coexist with external record leaves. Only
        ;; whole ports can receive this argument. Each still needs an original
        ;; positional witness, and the other captures must survive unchanged.
        (let [ports (into #{} (filter #(= 1 (count (second %)))) external-targets)]
          {:primary (:target site) :ports ports :removed ports})
        (when-let [{:keys [address type type-id]} (record-port analysis call-sites)]
          (when (and (uuid? type-id) (= (count external-targets) (count external-captures)))
            (let [groups (group-by (fn [{[scope path] :target}] [scope (vec (butlast path))]) external-captures)
                  records (mapv #(record-port analysis %) (vals groups))]
              (when (every? #(= [type type-id] ((juxt :type :type-id) %)) records)
                {:primary address :ports (set (map :address records)) :removed external-targets}))))))))


(defn- proved-projections
  [{:keys [raw rows fields history original stamps list-uses occupied]} analysis edges
   {:keys [from to mode binding-id target-fn-id]}]
  (let [{:keys [fn-id slot-id] :as writer} (raw binding-id)
        stored (rows binding-id)
        closure (get-in analysis [:closures from])
        {:keys [primary ports removed]} (parameter-layout analysis closure)]
    (when (and writer (= :graph-callable mode) primary (seq ports)
               (nil? (:org-id writer)) (= target-fn-id (:ref-fn-id writer))
               (= [binding-id fn-id [] [slot-id] target-fn-id "ref"]
                  (mapv stored [:id :fn-id :scope-path :target-path :ref-fn-id :expression-kind])))
      (let [effective (get-in original [:binding-by-fn-slot [fn-id slot-id]])
            {:keys [parameter readers] :as evidence} (original-ports original fn-id effective)
            transport #(scoped-reader analysis edges list-uses to % fields)
            witnessed (mapv transport readers)
            primary-readers (filter (fn [[{:keys [primary?]} addresses]]
                                      (and primary? (contains? addresses primary)))
                                    (map vector readers witnessed))
            target (conj ports primary)
            stamp (ordinary/archived-writer-stamp stamps writer)]
        (when (and stamp (= (:parameters closure) [parameter]) (seq readers) (every? seq witnessed)
                   (= 1 (count primary-readers))
                   (= target (set/intersection target (into #{} cat witnessed)))
                   (every? #(some target %) witnessed)
                   (revisions/same-readers? history fn-id writer evidence original-ports))
          (let [rows (mapv (partial projection writer (first from) primary) (sort ports))]
            (when (not-any? (comp occupied (juxt :fn-id :scope-path :target-path)) rows)
              {:rows rows :from from :stamp stamp :primary primary :targets ports :removed removed})))))))


(defn- callback-abis
  ([analysis] (callback-abis analysis #{}))
  ([analysis restored-readers]
   (update-vals (:closures analysis)
                #(cond-> (select-keys % [:parameters :call-sites :callable-type])
                   (and (seq restored-readers) (seq (:call-sites %)))
                   (update :call-sites (fn [sites] (filterv (complement (comp restored-readers :target)) sites)))))))


(defn- no-captured-reader-left?
  [analysis addresses]
  (not-any? addresses (mapcat (comp (partial map :target) :external-captures) (vals (:closures analysis)))))


(defn- same-public-inputs?
  [graph root analysis]
  (let [names (into #{} (map :name) (get-in analysis [:public-input :root :fields]))]
    (or (= names (:accepted (surface/surface-names root graph)))
        (= (into #{} (map (juxt :ext-name :slot-id)) (surface/surface-entries root graph))
           (into #{} (keep (fn [[path {:keys [kind address]}]]
                             (when (= :input-field kind)
                               [(peek path) (peek (second address))])))
                 (get-in analysis [:public-input :routes]))))))


(defn- verify
  [before after claims]
  (let [targets (into #{} (mapcat :removed) claims)]
    (and (= :checked (:status before) (:status after))
         (= (:dependencies before) (:dependencies after))
         ;; A proved positional read may also have been exposed to an outer
         ;; callback. It now receives the argument from its checked projection.
         (= (callback-abis before targets) (callback-abis after))
         (lexical/surviving-leaves-match? before after targets)
         (no-captured-reader-left? after targets)
         (every? (fn [{:keys [from primary targets removed]}]
                   (and (= (filterv (complement (comp removed :target))
                                    (get-in before [:closures from :external-captures]))
                           (get-in after [:closures from :external-captures]))
                        (every? (fn [[[_ path] :as address]]
                                  (= {:kind :projection :scope (first primary) :path (second primary)}
                                     (get-in after [:scopes path :bindings address :expression])))
                                targets)))
                 claims))))


(defn- distinct-projections
  [claims]
  ;; Many mounted occurrences can prove the same physical writer and stamp.
  ;; Retain every occurrence for verification and write that projection once.
  (let [writes (into [] (distinct) (for [{:keys [rows stamp]} claims row rows] [stamp row]))
        rows (mapv second writes)]
    (when (and (seq rows) (= (count rows)
                             (count (set (map :id rows)))
                             (count (set (map (juxt :fn-id :scope-path :target-path) rows)))))
      writes)))


(defn- replay-root
  [source plan history trusted root finish & [versioned?]]
  (let [original ((:graph history) (:latest history))
        target (migration/target-snapshot source plan)
        read-target (if versioned?
                      (fn [candidate] ((revisions/structured-target-at source candidate) (:latest history)))
                      (partial migration/target-snapshot source))
        snapshot (if versioned? (read-target plan) target)
        rows (index-rows (:input-binding snapshot))
        branch (get-in source [:branch 0 :id])
        lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
        environment {:raw (index-rows (:binding source)) :rows rows :fields (index-rows (:slot target))
                     :history history :original original
                     :stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                              :functions (group-by :fn-id (:fn-version source))}
                     :occupied (into #{} (map (juxt :fn-id :scope-path :target-path)) (vals rows))
                     :list-uses (scoped/list-uses source rows lists branch)}
        analyze #(:analysis (compile/analyze-stored (view/collect-frozen root (frozen-index %)) root trusted))
        before (analyze snapshot)
        edges (set (map (juxt :binding-id :target-fn-id :to) (:dependencies before)))
        claims (keep (partial proved-projections environment before edges) (:dependencies before))]
    (if-let [writes (distinct-projections claims)]
      (let [candidate (reduce (fn [p [stamp group]]
                                (projections/install-projections p target (mapv second group) [stamp]))
                              plan (sort-by (comp :id key) (group-by first writes)))
            after (analyze (read-target candidate))]
        (or (when (verify before after claims)
              (finish original after
                      (assoc-in candidate [:mapping :positional-callback-captures root] (set (map :from claims)))))
            plan))
      plan)))


(defn replay-with-complete-surface
  "Allow a caller to finish an atomic replay after the positional readers
   are proved. The finishing stage owns the final public input check.
   The versioned option analyzes the selected declarations and bindings."
  [source plan history trusted root finish & [{:keys [versioned?]}]]
  (replay-root source plan history trusted root
               (fn [_ _ candidate] (finish candidate)) versioned?))


(defn replay
  "Replay only complete physical reader cohorts of mounted positional callbacks."
  [source plan history trusted roots]
  (if (and (:graph history) (seq roots))
    (reduce (fn [current root]
              (try (replay-root source current history trusted root
                                (fn [original after candidate]
                                  (when (same-public-inputs? original root after) candidate)))
                   (catch clojure.lang.ExceptionInfo error
                     (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                       current
                       (throw error)))))
            plan (sort roots))
    plan))


(defn- boolean-readers
  [graph owner field value]
  (let [trace (routes/origin-cell-index graph owner {field value})]
    (when (:complete? trace)
      (into #{} (keep (fn [{:keys [reader origin]}]
                        (when (= [:supplied field value] (mapv origin [:kind :input-key :value]))
                          reader)))
            (:reads trace)))))


(defn- search-readers
  [graph owner writer]
  (let [cohort (original-ports graph owner writer)
        query (:readers (routes/supplied-reader-ownership graph owner :q))
        descriptions (boolean-readers graph owner :descriptions? true)]
    (when (and (= :cohort (:parameter cohort)) (seq (:readers cohort)) (seq query) (seq descriptions)
               (= descriptions (boolean-readers graph owner :descriptions? false)))
      {:cohort (:readers cohort) :options {:q query :descriptions? descriptions}})))


(defn- plain-relay?
  [row source]
  (and row
       (= ["projection" [] source false]
          (mapv row [:expression-kind :projection-scope-path :projection-path :value-present]))
       (not-any? some? (map row [:org-id :type-override-fn-id :required :description
                                 :terminal :public-name :resolver-fn-id :ref-fn-id :value]))))


(defn- existing-relay
  [{:keys [by-id bindings fns members]} [scope path :as address]]
  (or (some (fn [n]
              (let [callee (:ref-fn-id (by-id (nth scope (dec n))))
                    input (get-in fns [callee :input-type-fn-id])
                    suffix (subvec scope n)
                    [row & others] (filter #(= [suffix path] (mapv % [:scope-path :target-path]))
                                           (bindings callee))]
                (when (and (empty? others) (plain-relay? (dissoc row :type-override-fn-id) path)
                           (some #(= path [(:slot-id %)]) (members input)))
                  [(subvec scope 0 n) path])))
            (range 1 (count scope)))
      address))


(defn- cohort-addresses
  [{:keys [bindings]} uses readers]
  (into #{}
        (mapcat (fn [{:keys [reader ports]}]
                  (let [{:keys [fn-id slot-id] path :uses} reader]
                    (for [port ports
                          :when (or (= slot-id port)
                                    (not-any? #(and (= [[] [port]] (mapv % [:scope-path :target-path]))
                                                    (plain-relay? (dissoc % :type-override-fn-id) [slot-id]))
                                              (bindings fn-id)))]
                      (scoped/replay-address uses [path [port]])))))
        readers))


(defn- archived-search-copy
  [{:keys [stamps archived rows versions]} target raw-paths
   {:keys [fn-id id scope-path target-path projection-path] :as row}]
  (let [field (first projection-path)]
    (when (and (contains? (raw-paths field) (existing-relay target [scope-path target-path]))
               (plain-relay? row [field]) (= row (get-in target [:by-id id]))
               (not (rows id)))
      (let [writer (archived (ids/binding-id fn-id field))]
        (when-let [stamp (ordinary/archived-writer-stamp stamps writer)]
          (when (and (= id (migration/derived-id :archived-ordinary-lexical-reader (:id writer) scope-path target-path))
                     (= [(ordinary/projection-version stamp row)] (versions id)))
            id))))))


(defn- search-projections
  [{:keys [binding-id]} owner field addresses]
  (mapv (fn [[scope path]]
          {:id (migration/derived-id :archived-cohort-input binding-id owner scope path)
           :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
           :value-present false :projection-scope-path [] :projection-path [field]})
        (sort addresses)))


(defn- install-search-cohort
  [source plan target stamp environments owner selection heirs readers]
  (let [{:keys [cohort options]} readers
        {:keys [uses] :as context} environments
        input (get-in target [:fns selection :input-type-fn-id])
        position (inc (reduce max -1 (keep :position (get-in target [:members input]))))
        field (ids/slot-id selection :cohort)
        slot {:id field :name "cohort" :type-fn-id (ids/fn-id "web.crud" :_graph-cohort-shape) :required true}
        member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field :position position}
        version (assoc (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                       :id (migration/derived-id :archived-cohort-member-version (:id member) (:id stamp))
                       :fn-slot-id (:id member))
        version (merge member version)
        raw-paths (into {} (map (fn [[name readers]]
                                  [(ids/slot-id owner name)
                                   (into #{} (map #(scoped/replay-address uses [(:uses %) [(:slot-id %)]])) readers)]))
                        options)
        paths (update-vals raw-paths #(into #{} (map (partial existing-relay target)) %))
        copies (into #{} (comp (mapcat (:bindings target))
                               (keep (partial archived-search-copy context target paths))) heirs)
        inherited (into [] (mapcat (fn [[option paths]]
                                     (search-projections stamp owner option paths)))
                        paths)
        projections (into inherited (search-projections stamp selection field (cohort-addresses target uses cohort)))]
    (when (and (uuid? input) (contains? (:fns target) (:type-fn-id slot))
               (not (contains? (:fields target) field)) (seq projections))
      (let [candidate (-> plan
                          (update-in [:additions :input-binding] #(filterv (complement (comp copies :id)) %))
                          (update-in [:additions :input-binding-version]
                                     #(filterv (complement (comp copies :input-binding-id)) %))
                          (update-in [:mapping :binding-origins] #(into {} (remove (comp copies val)) %))
                          (update-in [:additions :slot] conj slot)
                          (update-in [:additions :fn-slot] conj member)
                          (update-in [:additions :fn-slot-version] conj version))
            indexed (ordinary/index-target source candidate)
            installed (reduce #(ordinary/append-archived-projection %1 indexed stamp %2) candidate projections)]
        (when (= (count projections) (- (count (get-in installed [:additions :input-binding]))
                                        (count (get-in candidate [:additions :input-binding]))))
          installed)))))


(defn replay-search-cohort
  "Restore the stock search selector's positional cohort and its captured inputs."
  [source plan {:keys [graph latest] :as history} trusted]
  (let [owner (ids/fn-id "web.crud" :graph-search)
        native (ids/fn-id "web.crud" :_project-graph-cohort)
        port (ids/slot-id native :selector)
        original (when graph (graph latest))
        writer (get-in original [:binding-by-fn-slot [owner port]])
        selection (:ref-fn-id writer)
        branch (get-in source [:branch 0 :id])
        stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        selector-versions (get-in stamps [:functions selection])
        signature (get-in trusted [native :signature])]
    (or
      (when (and (= [native] (get-in original [:fn-map owner :parent-ids]))
                 (= selection (ids/fn-id "web.crud" :_search-selection))
                 (= #{:db} (:effects signature))
                 (= #{:cohort} (set (keys (get-in signature [:args :selector 1]))))
                 (= #{} (get-in signature [:args :selector 3]))
                 (= 1 (count selector-versions)))
        (when-let [stamp (ordinary/archived-writer-stamp stamps writer)]
          (when (= (mapv stamp [:branch-id :change-id :change-revision])
                   (mapv (first selector-versions) [:branch-id :change-id :change-revision]))
            (when-let [readers (search-readers original owner writer)]
              (when (revisions/same-readers? history owner writer readers search-readers)
                (let [target (ordinary/index-target source plan)
                      heirs (into #{} (keep (fn [{:keys [id]}]
                                              (when (some #{owner} (rest (lookups/inheritance-chain* id original))) id)))
                                  (:fn source))
                      lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                      context {:stamps stamps :archived (index-rows (:binding source))
                               :rows (into #{} (map :id) (:input-binding source))
                               :versions (group-by :input-binding-id (get-in plan [:additions :input-binding-version]))
                               :uses (scoped/list-uses source (:by-id target) lists branch)}]
                  (when-let [candidate (install-search-cohort source plan target stamp context owner selection heirs readers)]
                    (let [indexed (ordinary/index-target source candidate)]
                      (try
                        (doseq [root (conj heirs owner selection)]
                          (compile/compile-stored (view/collect-frozen root indexed) root trusted))
                        candidate
                        (catch clojure.lang.ExceptionInfo error
                          (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                            (throw error))))))))))))
      plan)))


(defn- search-inputs?
  [idx graph owner root options analysis]
  (let [public (mapv :name (get-in analysis [:public-input :root :fields]))
        installed (group-by :source (:projections analysis))]
    (and (= :checked (:status analysis))
         (= public (if (= owner root) [:q :descriptions?] [:request]))
         (every?
           (fn [[field paths]]
             (let [address [[root []] [field]]
                   edges (installed address)
                   reads (map (fn [{[[_ via] target] :from}] [via target]) edges)
                   writer (get-in graph [:binding-by-fn-slot [root field]])
                   current (get-in idx [:by-id (:id writer)])]
               (and (seq paths) (= (count edges) (count paths)) (= (set reads) paths)
                    (if (= owner root)
                      (nil? writer)
                      (and (= (:id writer) (get-in analysis [:scopes [] :bindings address :binding-id]))
                           (= [root [] [field]] (mapv current [:fn-id :scope-path :target-path]))
                           (if (= field (ids/slot-id owner :descriptions?))
                             (and (:value-present writer) (:value-present current)
                                  (boolean? (:value writer)) (= (:value writer) (:value current)))
                             (and (uuid? (:ref-fn-id writer)) (= (:ref-fn-id writer) (:ref-fn-id current)))))))))
           options))))


(defn verify-search
  "The archived discovery probe misses the boolean operand. Require identical
   true and false traces, then check every installed query and flag read."
  [source plan {:keys [graph latest cuts births] :as history} original trusted]
  (let [owner (ids/fn-id "web.crud" :graph-search)
        selection (ids/slot-id (ids/fn-id "web.crud" :_project-graph-cohort) :selector)
        roots (when graph (conj (set (get-in (graph latest) [:children-by-fn owner])) owner))
        pending (set (keep #(when (= :rename-projection-required (:code %)) (:id %)) (:exceptions plan)))]
    (or
      (when (and (pending owner) (< 1 (count roots)) (= 1 (count (:branch source)))
                 (contains? cuts (births owner)) (every? #(= (births owner) (births %)) roots))
        (let [g (graph latest)
              writer (get-in g [:binding-by-fn-slot [owner selection]])
              reads (original #(search-readers g owner writer))
              target (revisions/structured-target-at source plan)
              lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
              check-cut
              (fn [cut]
                (let [snapshot (graph cut)
                      idx (ordinary/index-target (target cut) {})
                      uses (scoped/list-uses source (:by-id idx) lists (get-in source [:branch 0 :id]))
                      paths (into {} (for [[label sites] (:options reads)]
                                       [(ids/slot-id owner label)
                                        (set (for [site sites]
                                               (existing-relay idx (scoped/replay-address uses [(:uses site) [(:slot-id site)]]))))]))]
                  (every? (fn [root]
                            (and (or (= owner root)
                                     (and (= [owner] (get-in snapshot [:fn-map root :parent-ids]))
                                          (= [:request] (original #(:names (surface/surface-names root snapshot))))))
                                 (search-inputs? idx snapshot owner root paths
                                                 (:analysis (compile/compile-stored (view/collect-frozen root idx) root trusted)))))
                          roots)))]
          (when (and reads (= (:ref-fn-id writer) (ids/fn-id "web.crud" :_search-selection))
                     (original #(revisions/same-readers? history owner writer reads search-readers))
                     (every? check-cut (subseq cuts >= (births owner))))
            (update plan :exceptions #(filterv (fn [{:keys [code id]}]
                                                 (not (and (= code :rename-projection-required) (roots id)))) %)))))
      plan)))


(defn- same-search-batch?
  [stamp last-cut events]
  (let [batch (juxt :branch-id :change-id :change-revision :author-id :author-label)
        start (:created-at stamp)]
    (and (uuid? (:change-id stamp)) (pos-int? (:change-revision stamp))
         (seq events) (every? #(and % (= (batch stamp) (batch %))
                                    (= (class start) (class (:created-at %)))
                                    (not (neg? (compare (:created-at %) start)))) events)
         (= last-cut (last (sort (map :created-at events)))))))


(defn installed-search
  "Replay an installed selector after its final operand batch. Prove the
   query and flag separately because the old surface omitted the flag."
  [{:keys [source graph target root histories list-paths projected] :as ctx} plan trusted owner heirs closure]
  (let [native (ids/fn-id "web.crud" :_project-graph-cohort)
        writer (get-in graph [:binding-by-fn-slot [owner (ids/slot-id native :selector)]])
        selection (:ref-fn-id writer)
        stamp (revisions/single-root-event root (get-in histories [:binding (:id writer)]))
        birth (revisions/single-root-event root (get-in histories [:fn selection]))
        change (juxt :change-id :change-revision)
        signature (get-in trusted [native :signature])]
    (when (and (= [native] (get-in graph [:fn-map owner :parent-ids]))
               (= selection (ids/fn-id "web.crud" :_search-selection))
               stamp birth (= (change stamp) (change birth))
               (= (:id writer) (:binding-id stamp)) (= selection (:ref-fn-id stamp))
               (= #{:db} (:effects signature))
               (= #{:cohort} (set (keys (get-in signature [:args :selector 1]))))
               (= #{} (get-in signature [:args :selector 3])))
      (when-let [readers (search-readers graph owner writer)]
        (let [uses @list-paths
              paths (into {} (for [[label sites] (:options readers)]
                               [(ids/slot-id owner label)
                                (set (for [site sites]
                                       (existing-relay target (scoped/replay-address uses [(:uses site) [(:slot-id site)]]))))]))
              addresses (concat (mapcat val paths) (cohort-addresses target uses (:cohort readers)))
              events (map #(revisions/single-root-event root (projected %)) (set (mapcat first addresses)))
              last-cut (last (revisions/closure-cuts ctx closure))]
          (when (and (same-search-batch? stamp last-cut events)
                     (every? #(= [owner] (get-in graph [:fn-map % :parent-ids])) heirs))
            ;; Installed children retain their original writers. Only the
            ;; archive pass may replace a generated copy on a child.
            (when-let [trial (install-search-cohort source plan target stamp {:uses uses} owner selection #{} readers)]
              {:plan trial :stamp stamp :options paths})))))))


(defn installed-search-inputs?
  "Check every historical query and boolean reader on each installed root."
  [target graph owner roots options analyze]
  (every? #(search-inputs? target graph owner % options (analyze %)) roots))
