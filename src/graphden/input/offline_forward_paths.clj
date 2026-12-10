(ns graphden.input.offline-forward-paths
  "Prove complete, branch-local scalar forwarding to nested native readers."
  (:require
    [graphden.executor.compile-eager :as eager]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.source-env-routes :as routes]))


(defn- observations
  [graph owner alias source supplied marker entries]
  (let [index (routes/origin-cell-index graph owner (surface/translate-arguments entries supplied))]
    (when (:complete? index)
      (let [reads (filter (fn [{:keys [reader origin]}]
                            (or (#{source alias} (:slot-id reader))
                                (and (= :supplied (:kind origin)) (identical? marker (:value origin)))))
                          (:reads index))
            [origin & others] (distinct (map :origin reads))
            readers (into #{} (map :reader) reads)]
        (when (and origin (empty? others)
                   (or (not= :writer (:kind origin)) (= readers (get-in index [:readers-by-origin origin])))
                   (every? #(and (= source (:slot-id %)) (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))
                                 (= #{source} (routes/native-reader-slots graph %))) readers))
          {:readers readers :origin origin :frames (into #{} (map first) (:original-frames index))})))))


(defn- free-observations
  [read accepted entries field marker]
  (let [full (assoc (zipmap accepted accepted) field marker)
        [alone all absent others explicit-nil :as runs]
        (mapv read [{field marker} full {} (dissoc full field) {field nil}])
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


(defn- literal-observations
  [ctx owner alias read accepted]
  (let [empty-input (read {}) full (read (zipmap accepted accepted))
        origin (:origin empty-input)
        row (get-in ctx [:bindings-by-id (:binding-id origin)])]
    (when (and empty-input full (= (:readers empty-input) (:readers full)) (= origin (:origin full))
               (= [:writer :value [] [] alias] (mapv origin [:kind :writer-kind :uses :callbacks :slot-id]))
               row (:value-present row) (not-any? some? (map row [:ref-fn-id :resolver-fn-id :list-append :list-closed :terminal :type-override-fn-id]))
               (= alias (:slot-id row)) (some #{(:fn-id row)} (lookups/inheritance-chain* owner (:graph ctx))))
      [empty-input full])))


(defn- frame-readers
  [{:keys [graph last-birth fn-birth] :as ctx} owner alias source field birth declaring?]
  (let [accepted (:accepted (surface/surface-names owner graph))
        entries (surface/surface-entries owner graph)
        marker (Object.)
        read #(observations graph owner alias source % marker entries)
        runs (if (accepted field)
               (free-observations read accepted entries field marker)
               (when-not declaring? (literal-observations ctx owner alias read accepted)))]
    (when (and (seq runs) (fn-birth owner))
      (let [frames (into #{owner} (mapcat :frames) runs)
            cutoff (max birth (fn-birth owner))]
        (when (every? #(and (fn-birth %) (<= (last-birth % Long/MAX_VALUE) cutoff))
                      (mapcat #(lookups/inheritance-chain* % graph) frames))
          (:readers (first runs)))))))


(defn- ref-steps
  [{:keys [graph bindings-by-id list-uses list-rows]} owner edge birth]
  (let [frame (eager/resolved-frame owner graph)
        ports (concat (:bindings frame) (:env-bindings frame))
        refs (filter #(and (= :ref (:kind %)) (= edge (:id (::bindings/origin (meta %))))) ports)
        lists (for [port (:bindings frame) :when (= :seq (:kind port)) item (:items port) :when (= edge (:id item))] port)
        row (bindings-by-id edge)]
    (when (= 1 (+ (count refs) (count lists)))
      (if row
        (let [port (first refs)]
          (when (and port (= (:ref-fn-id row) (:ref-id port)) (not (:is-fn port)) (not (:produces-callable? port))
                     (not (:value-present row)) (not-any? some? (map row [:value :resolver-fn-id :list-append :list-closed :terminal])))
            [{:id edge :target-path [(:slot-id row)] :ref-fn-id (:ref-fn-id row)}]))
        (when-let [{:keys [path revision]} (list-uses edge)]
          (let [[append item] path]
            (when (and (= 2 (count path)) (= edge item) (= [append] (:list-binding-ids (first lists))) (<= revision birth))
              (mapv #(select-keys (list-rows %) [:id :target-path :ref-fn-id]) path))))))))


(defn- trail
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


(defn prove
  "Each descendant either has the same named readers or pins their source
   with one selected, unchanged literal. Preserve each entire use path."
  [{:keys [graph descendants] :as ctx} owner alias source field birth]
  (let [children (remove #{owner} (descendants owner))
        readers (frame-readers ctx owner alias source field birth true)]
    (when (and (seq readers) (= 1 (count (set (map :fn-id readers))))
               (some #(next (:uses %)) readers)
               (every? #(= readers (frame-readers ctx % alias source field birth false)) children))
      (let [paths (mapv #(trail ctx owner % birth) readers)
            owners (into #{} (mapcat #(lookups/inheritance-chain* % graph)) (cons owner children))]
        (when (and (every? seq paths) (= (count paths) (count (distinct paths))))
          (for [steps (sort-by #(mapv :id %) paths)]
            {:scope (mapv :id steps)
             :steps steps
             :owners owners
             :lineages (into [owners] (map (fn [{:keys [ref-fn-id]}] (conj (set (lookups/inheritance-chain* ref-fn-id graph)) ref-fn-id))) steps)}))))))


(defn visible-trail?
  "Every intermediate reference and the terminal projection must be the sole
   applicable row, including rows authored in enclosing scopes."
  [at-path {:keys [row steps lineages]}]
  (let [path (:scope-path row)]
    (every? (fn [[i step]]
              (let [applicable (for [j (range (inc i))
                                     r (at-path [(subvec path j i) (:target-path step)])
                                     :when ((lineages j) (:fn-id r))]
                                 r)
                    [one & more] applicable]
                (and (empty? more) (= (:id step) (:id one)) (= (:ref-fn-id step) (:ref-fn-id one))
                     (= (if (< i (count steps)) "ref" "projection") (:expression-kind one)))))
            (map-indexed vector (conj steps row)))))
