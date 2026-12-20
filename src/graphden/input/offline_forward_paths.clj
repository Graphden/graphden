(ns graphden.input.offline-forward-paths
  "Prove complete, branch-local forwarding to nested native readers."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.source-env-routes :as routes]))


(defn- observations
  [{:keys [graph nested-receiver]} owner input-alias source supplied marker entries]
  (let [input-read (if nested-receiver routes/forwarding-origin-index routes/origin-cell-index)
        index (input-read graph owner (surface/translate-arguments entries supplied))]
    (when (:complete? index)
      (let [reads (filter (fn [{:keys [reader origin]}]
                            (or (#{source input-alias} (:slot-id reader))
                                (and (= :supplied (:kind origin)) (identical? marker (:value origin)))))
                          (:reads index))
            [origin & others] (distinct (map :origin reads))
            readers (into #{} (map :reader) reads)]
        (when (and origin (empty? others)
                   (or (not= :writer (:kind origin)) (= readers (get-in index [:readers-by-origin origin])))
                   (every? #(and (= source (:slot-id %)) (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))
                                 (= #{(or (:native nested-receiver) source)} (routes/native-reader-slots graph %))) readers))
          {:readers readers :origin origin :frames (into #{} (map first) (:original-frames index))})))))


(defn- free-observations
  [input-read accepted entries field marker]
  (let [full (assoc (zipmap accepted accepted) field marker)
        [alone all absent others explicit-nil :as runs]
        (mapv input-read [{field marker} full {} (dissoc full field) {field nil}])
        key (get-in alone [:origin :input-key])]
    (when (and (some? key) (every? some? runs) (apply = (map :readers runs))
               (every? #(and (= :supplied (get-in % [:origin :kind]))
                             (identical? marker (get-in % [:origin :value]))) [all alone])
               (= (select-keys (:origin alone) [:kind :input-key]) (select-keys (:origin all) [:kind :input-key])
                  (select-keys (:origin explicit-nil) [:kind :input-key]))
               (nil? (get-in explicit-nil [:origin :value]))
               (every? #(= :absent (get-in % [:origin :kind])) [absent others])
               (not-any? #(contains? (surface/translate-arguments entries {% marker}) key) (disj accepted field)))
      runs)))


(defn- bound-data-observations
  [{:keys [graph nested-receiver bindings-by-id list-rows]} owner input-alias input-read accepted]
  (let [empty-input (input-read {}) full (input-read (zipmap accepted accepted))
        origin (:origin empty-input)
        row (bindings-by-id (:binding-id origin))]
    (when (and empty-input full (= (:readers empty-input) (:readers full)) (= origin (:origin full))
               (= [:writer [] [] input-alias] (mapv origin [:kind :uses :callbacks :slot-id]))
               row (= input-alias (:slot-id row)) (some #{(:fn-id row)} (lookups/inheritance-chain* owner graph)))
      (case (:writer-kind origin)
        :value
        (when (and (:value-present row)
                   (not-any? some? (map row [:ref-fn-id :resolver-fn-id :list-append :list-closed :terminal :type-override-fn-id])))
          [empty-input full])

        :seq
        (when-let [emitted (and nested-receiver (bindings/list-binding? row) (list-rows (:id row)))]
          (when (= [(:fn-id row) [] [input-alias] "ref"]
                   (mapv emitted [:fn-id :scope-path :target-path :expression-kind]))
            (let [pin {:id (:id emitted) :fn-id (:fn-id emitted) :field input-alias :target (:ref-fn-id emitted)
                       :owners (set (lookups/inheritance-chain* owner graph))}]
              (mapv #(assoc % :pin pin) [empty-input full]))))

        nil))))


(defn- physical-readers?
  [graph readers source native]
  (and (seq readers)
       (every? #(and (= source (:slot-id %)) (seq (:uses %))
                     (empty? (:callbacks %)) (nil? (:item-id %))
                     (= #{native} (routes/native-reader-slots graph %))) readers)))


(defn- focused-index
  [{:keys [graph nested-receiver reader-history]} input-read]
  (let [index (input-read graph)]
    (if (and nested-receiver (not (:complete? index))
             (= :owner (some-> index :answers ::routes/origins :error ex-data :reason)))
      (if-let [retired (some-> reader-history deref :retired-graph deref)]
        (some-> (input-read retired)
                ;; Apply revision checks to live frames. The reader and
                ;; every forwarding edge also get checked on the live graph.
                (update :frame-fn-ids #(into #{} (filter (:fn-map graph)) %)))
        index)
      index)))


(defn- focused-literal
  [{:keys [graph nested-receiver] :as ctx} owner source row arguments]
  (let [id (:id row)
        index (focused-index ctx #(routes/literal-reader-index % owner row arguments))
        [origin & others] (keys (:readers-by-origin index))
        readers (get-in index [:readers-by-origin origin])]
    (when (and (:complete? index) (empty? others) (= id (:binding-id origin))
               (= [:writer :value [] [] (:slot-id row)] (mapv origin [:kind :writer-kind :uses :callbacks :slot-id]))
               (physical-readers? graph readers source (:native nested-receiver)))
      {:readers readers :frames (conj (:frame-fn-ids index) (:fn-id row))})))


(defn- focused-literals
  [{:keys [graph] :as ctx} owner input-alias source entries accepted]
  (when-let [row (some #(get-in graph [:binding-by-fn-slot [% input-alias]]) (lookups/inheritance-chain* owner graph))]
    (when (and (:value-present row)
               (not-any? some? (map row [:ref-fn-id :resolver-fn-id :list-append :list-closed :terminal :type-override-fn-id])))
      (let [observe #(focused-literal ctx owner source row (surface/translate-arguments entries %))
            [empty-input full :as runs] (mapv observe [{} (zipmap accepted accepted)])]
        (when (and empty-input full (= (:readers empty-input) (:readers full)))
          runs)))))


(defn- selected-reference
  [{:keys [graph nested-receiver] :as ctx} owner source row arguments]
  (let [index (focused-index ctx #(routes/reference-reader-index % owner row arguments))
        id (:id row)
        [origin & others] (filter #(and (= id (:binding-id %)) (= [] (:uses %))) (keys (:readers-by-origin index)))
        readers (get-in index [:readers-by-origin origin])
        [decl & duplicates] (get-in index [:initializers origin])
        [invocation & more] (get-in index [:invocations origin])
        native (or (:native nested-receiver) source)]
    (when (and (:complete? index) (seq readers) (empty? others) (empty? duplicates) (empty? more)
               (= [:writer :ref [] [] (:slot-id row)] (mapv origin [:kind :writer-kind :uses :callbacks :slot-id]))
               (= row (:binding decl)) (= :value (:mode decl))
               (= {:fn-id owner :uses [] :callbacks []} (:declaration-frame decl))
               (= :captured-value (:evaluation invocation))
               (= {:fn-id (:ref-fn-id row) :uses [id] :callbacks []} (:frame invocation))
               (physical-readers? graph readers source native))
      {:readers readers :frames (conj (:frame-fn-ids index) (:fn-id row) (:ref-fn-id row))
       :pin {:id id :fn-id (:fn-id row) :field (:slot-id row) :target (:ref-fn-id row)
             :owners (set (lookups/inheritance-chain* owner graph))}})))


(defn- initializer-input
  [graph owner row entries accepted]
  (let [id (:id row)
        target (:ref-fn-id row)
        index #(routes/reference-initializer-index graph owner row (surface/translate-arguments entries %))
        empty-input (index {})
        [entry & others] (:reads empty-input)
        reader (:reader entry)
        field (:slot-id reader)
        name (:name reader)
        marker (Object.)]
    (when (and (:complete? empty-input) reader (empty? others) (= :absent (get-in entry [:origin :kind]))
               (= [id] (:uses reader)) (= target (:fn-id reader)) (= [] (:callbacks reader))
               (nil? (:item-id reader)) (accepted name)
               (not-any? #(= name (keyword (get-in graph [:slot-map % :name]))) (lookups/fn-owned-slot-ids owner graph)))
      (let [full (index (assoc (zipmap accepted accepted) name marker))
            [hit & extra] (:reads full)
            [native & rest-native] (routes/native-reader-slots graph reader)]
        (when (and (:complete? full) (= reader (:reader hit)) (empty? extra)
                   (= :supplied (get-in hit [:origin :kind])) (= field (get-in hit [:origin :input-key]))
                   (identical? marker (get-in hit [:origin :value]))
                   (not-any? #(contains? (surface/translate-arguments entries {% marker}) field) (disj accepted name))
                   native (empty? rest-native) (= native (or (get-in graph [:slot-map field :source-slot-id]) field)))
          {:field field :native native :lineage (set (lookups/inheritance-chain* target graph))})))))


(defn- reference-observations
  [{:keys [graph nested-receiver] :as ctx} owner input-alias source entries accepted]
  (let [row (some #(get-in graph [:binding-by-fn-slot [% input-alias]]) (lookups/inheritance-chain* owner graph))]
    (when (and (:ref-fn-id row) (not (:value-present row))
               (not-any? some? (map row [:value :type-override-fn-id :resolver-fn-id :list-append :list-closed :terminal])))
      (let [observe #(selected-reference ctx owner source row (surface/translate-arguments entries %))
            [empty-input full :as runs] (mapv observe [{} (zipmap accepted accepted)])]
        (when (and empty-input full (= (:readers empty-input) (:readers full)) (= (:pin empty-input) (:pin full)))
          (if nested-receiver
            runs
            (when-let [input (initializer-input graph owner row entries accepted)]
              (mapv #(assoc-in % [:pin :input] input) runs))))))))


(defn- reader-observations
  [{:keys [graph nested-receiver] :as ctx} owner input-alias source field declaring?]
  (let [accepted (:accepted (surface/surface-names owner graph))
        entries (surface/surface-entries owner graph)
        parameter (or (accepted field)
                      (when nested-receiver
                        (let [[entry & others] (filter #(= source (:slot-id %)) entries)]
                          (when (empty? others) (accepted (:ext-name entry))))))
        marker (Object.)
        input-read #(observations ctx owner input-alias source % marker entries)]
    (if parameter
      (free-observations input-read accepted entries parameter marker)
      (when-not declaring?
        (or (reference-observations ctx owner input-alias source entries accepted)
            (bound-data-observations ctx owner input-alias input-read accepted)
            (when nested-receiver
              (focused-literals ctx owner input-alias source entries accepted)))))))


(defn- same-readers-at-cutoffs?
  [{:keys [reader-history] :as ctx} owner input-alias source field declaring? cutoff expected]
  (when-let [{:keys [graph cuts latest]} (some-> reader-history deref)]
    (let [past (subseq cuts >= cutoff < latest)]
      (and (seq past)
           (every? (fn [revision]
                     (let [historical (assoc ctx :graph (graph revision) :reader-history nil)
                           first-run (first (reader-observations historical owner input-alias source field declaring?))]
                       (= expected (select-keys first-run [:readers :pin]))))
                   past)))))


(defn- frame-readers
  [{:keys [graph nested-receiver last-birth fn-birth] :as ctx} owner input-alias source field birth declaring?]
  (when-let [owner-birth (fn-birth owner)]
    (when-let [runs (seq (reader-observations ctx owner input-alias source field declaring?))]
      (let [frames (into #{owner} (mapcat :frames) runs)
            cutoff (max birth owner-birth)
            evidence (select-keys (first runs) [:readers :pin])]
        (when (or (every? #(and (fn-birth %) (<= (last-birth % Long/MAX_VALUE) cutoff))
                          (mapcat #(lookups/inheritance-chain* % graph) frames))
                  (and nested-receiver
                       (same-readers-at-cutoffs? ctx owner input-alias source field declaring? cutoff evidence)))
          evidence)))))


(defn- ref-steps
  [{:keys [graph bindings-by-id list-uses list-rows]} owner edge birth]
  (let [frame (eager/resolved-frame owner graph)
        ports (concat (:bindings frame) (:env-bindings frame))
        refs (filter #(and (= :ref (:kind %)) (= edge (:id (::bindings/origin (meta %))))) ports)
        lists (for [port (:bindings frame) :when (= :seq (:kind port)) item (:items port) :when (= edge (:id item))] port)
        row (bindings-by-id edge)]
    (if row
      (when (and (empty? lists)
                 (or (= 1 (count refs))
                     (and (= 2 (count refs)) (= #{true false} (set (map (comp boolean :env-name) refs)))))
                 (every? #(and (= row (::bindings/origin (meta %)))
                               (= (:ref-fn-id row) (:ref-id %))
                               (not (:is-fn %)) (not (:produces-callable? %))) refs)
                 (not (:value-present row)) (not-any? some? (map row [:value :resolver-fn-id :list-append :list-closed :terminal])))
        [{:id edge :target-path [(:slot-id row)] :ref-fn-id (:ref-fn-id row)}])
      (when (and (empty? refs) (= 1 (count lists)))
        (when-let [{:keys [path revision event]} (list-uses edge)]
          (let [[append item] path]
            (when (and (= 2 (count path)) (= edge item) (= [append] (:list-binding-ids (first lists)))
                       (if birth (and revision (<= revision birth)) event))
              (cond-> (mapv #(select-keys (list-rows %) [:id :target-path :ref-fn-id]) path)
                event (assoc-in [1 :item-event] event)))))))))


(defn trail
  "Resolve a reader to its original references and any migrated list operands."
  [ctx owner reader birth]
  (let [target (:fn-id reader)
        source (:slot-id reader)
        graph (:graph ctx)
        [member & others] (filter #(= source (:slot-id %))
                                  (mapcat #(get-in graph [:fn-slots-by-fn %]) (lookups/inheritance-chain* target graph)))]
    (when (and member (empty? others) (nil? (:input-default member)))
      (loop [current owner uses (:uses reader) steps []]
        (if-let [edge (first uses)]
          (when-let [more (ref-steps ctx current edge birth)]
            (recur (:ref-fn-id (peek more)) (next uses) (into steps more)))
          (when (= current target) steps))))))


(defn- type-only?
  [row]
  (and (:type-override-fn-id row) (false? (:value-present row))
       (not-any? some? (map row [:expression-kind :value :ref-fn-id :resolver-fn-id :required :description
                                 :terminal :list-append :list-closed :projection-path :projection-scope-path :public-name]))))


(defn receiver-type-metadata
  "Identify type-only receiver metadata that does not occupy a projected port."
  [graph target source]
  (let [domain (get-in graph [:slot-map source :type-fn-id])]
    (into {}
          (keep (fn [id]
                  (let [row (get-in graph [:binding-by-fn-slot [id source]])]
                    (when (and (type-only? row) (= domain (:type-override-fn-id row)))
                      [(:id row) [id domain]]))))
          (lookups/inheritance-chain* target graph))))


(defn- checked-trails
  [{:keys [graph] descendant-ids :descendants :as ctx} owner source birth observe]
  (let [children (remove #{owner} (descendant-ids owner))
        readers (:readers (observe owner true))
        inherited (when (seq readers) (mapv #(observe % false) children))]
    (when (and (seq readers) (= 1 (count (set (map :fn-id readers))))
               (or (:nested-receiver ctx) (some #(next (:uses %)) readers))
               (every? #(= readers (:readers %)) inherited))
      (let [paths (mapv #(trail ctx owner % birth) readers)
            owners (into #{} (mapcat #(lookups/inheritance-chain* % graph)) (cons owner children))]
        (when (and (every? seq paths) (= (count paths) (count (distinct paths))))
          (for [steps (sort-by #(mapv :id %) paths)]
            {:scope (mapv :id steps)
             :steps steps
             :pins (into #{} (keep :pin) inherited)
             :type-metadata (receiver-type-metadata graph (:ref-fn-id (peek steps)) source)
             :owners owners
             :lineages (into [owners] (map (fn [{:keys [ref-fn-id]}] (conj (set (lookups/inheritance-chain* ref-fn-id graph)) ref-fn-id))) steps)}))))))


(defn prove
  "Prove each named reader or inherited pin against its original uses.
   Each resulting projection retains the complete physical path."
  [ctx owner input-alias source field birth]
  (checked-trails ctx owner source birth #(frame-readers ctx %1 input-alias source field birth %2)))


(defn current-trails
  "Compare the live readers of every descendant. These are candidate paths
   only. The caller must prove visibility of each step in the raw history."
  [ctx owner input-alias source field]
  (checked-trails ctx owner source nil
                  #(first (reader-observations ctx %1 input-alias source field %2))))


(defn- visible-pin?
  [at-path {:keys [id fn-id field target owners input]}]
  (let [[one & more] (filter #(owners (:fn-id %)) (at-path [[] [field]]))]
    (and (uuid? target) one (empty? more) (= [id fn-id target "ref"] (mapv one [:id :fn-id :ref-fn-id :expression-kind]))
         (or (nil? input)
             (let [{:keys [field native lineage]} input
                   local (fn [path] (filter #(lineage (:fn-id %)) (at-path [[] [path]])))
                   [expression & extra] (local native)]
               (and (empty? (filter #(owners (:fn-id %)) (at-path [[id] [field]])))
                    (empty? (local field))
                    (or (= native field)
                        (and expression (empty? extra) (= "projection" (:expression-kind expression))
                             (= [] (:projection-scope-path expression)) (= [field] (:projection-path expression))))))))))


(defn visible-trail?
  "Every intermediate reference and the terminal binding must be the sole
   applicable row, including rows authored in enclosing scopes."
  [at-path {:keys [row steps lineages pins type-metadata]}]
  (let [path (:scope-path row)]
    (and (every? (partial visible-pin? at-path) pins)
         (every? (fn [[i step]]
                   (let [applicable (for [j (range (inc i))
                                          r (at-path [(subvec path j i) (:target-path step)])
                                          :when ((lineages j) (:fn-id r))
                                          :when (not (and (= i j (count steps)) (type-only? r)
                                                          (= [(:fn-id r) (:type-override-fn-id r)] (get type-metadata (:id r)))))]
                                      r)
                         [one & more] applicable]
                     (and (empty? more) (= (:id step) (:id one)) (= (:ref-fn-id step) (:ref-fn-id one))
                          (= (if (< i (count steps)) "ref" (:expression-kind row)) (:expression-kind one)))))
                 (map-indexed vector (conj steps row))))))
