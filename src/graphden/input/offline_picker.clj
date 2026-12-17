(ns graphden.input.offline-picker
  "Recover original lexical and public inputs in the stored type candidates picker."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private picker (ids/fn-id "app.routes" :api-types-candidates))
(def ^:private every-id (ids/fn-id "core.hof" :every?))
(def ^:private pred-port (ids/slot-id every-id :pred))
(def ^:private address (juxt :fn-id :scope-path :target-path))


(defn- sparse-forwarding-readers
  [graph owner writer]
  (let [{slot-id :slot-id} writer
        field (get-in graph [:slot-map slot-id])
        name (keyword (:name field))
        entries (surface/surface-entries owner graph)
        accepted (:accepted (surface/surface-names owner graph))
        marker (Object.)
        fill (zipmap (disj accepted name) (repeatedly #(Object.)))
        run #(routes/forwarding-origin-index graph owner (surface/translate-arguments entries %))
        alone (run {name marker})
        all (run (assoc fill name marker))
        absent (run fill)
        nil-input (run (assoc fill name nil))
        matches #(into #{} (keep (fn [{:keys [reader origin]}]
                                   (when (identical? marker (:value origin))
                                     [reader (:input-key origin)]))) (:reads %))
        empty-input (run {})
        nil-alone (run {name nil})
        ports (matches alone)
        readers (set (map first ports))
        states (fn [trace]
                 (into #{} (keep (fn [{:keys [reader origin]}]
                                   (when (readers reader)
                                     [reader (select-keys origin [:kind :input-key :value])]))) (:reads trace)))]
    (when (and (= (:id writer) (ids/binding-id owner slot-id)) (contains? accepted name)
               (every? :complete? [alone all absent nil-input empty-input nil-alone])
               (= ports (matches all)) (seq readers)
               (= (states alone) (states all)
                  (into #{} (map (fn [[reader key]] [reader {:kind :supplied :input-key key :value marker}])) ports))
               (every? #(and (= name (:name %)) (seq (:uses %)) (empty? (:callbacks %)) (nil? (:item-id %))) readers)
               (= (states empty-input) (states absent) (into #{} (map #(vector % {:kind :absent})) readers))
               (= (states nil-alone) (states nil-input) (into #{} (map (fn [[reader key]]
                                                                         [reader {:kind :supplied :input-key key :value nil}])) ports)))
      readers)))


(defn- sparse-forwarding-claim
  [target history original stamps uses occupied writer]
  (let [{:keys [id fn-id slot-id ref-fn-id value-present]} writer
        effective (get-in original [:binding-by-fn-slot [fn-id slot-id]])
        stamp (ordinary/archived-writer-stamp stamps writer)
        supplied (get-in target [:fns fn-id :input-type-fn-id])
        members (get-in target [:members supplied])
        name (get-in target [:fields slot-id :name])
        physical (when (and stamp (uuid? supplied) (contains? (:fns target) supplied) (string? name)
                            (= false value-present) (nil? ref-fn-id) effective
                            (not-any? some? (map writer [:resolver-fn-id :required :terminal :type-override-fn-id
                                                         :org-id :list-append :list-closed]))
                            (= [id fn-id [] [slot-id] nil]
                               (mapv (get-in target [:by-id id] {}) [:id :fn-id :scope-path :target-path :expression-kind]))
                            (not-any? #(= name (get-in target [:fields (:slot-id %) :name])) members))
                   (sparse-forwarding-readers original fn-id effective))
        ports (when (seq physical)
                (into #{} (map (fn [{reader :fn-id port :slot-id path :uses}]
                                 (conj (scoped/replay-address uses [path [port]]) reader))) physical))]
    (when (and (seq ports)
               (every? (fn [[scope path reader]]
                         (and (= reader (:ref-fn-id (get-in target [:by-id (peek scope)])))
                              (not (occupied [fn-id scope path])))) ports)
               (revisions/same-readers? history fn-id writer physical sparse-forwarding-readers))
      {:owner fn-id :writer id :stamp stamp :name name :sparse? true
       :position (inc (reduce max -1 (keep :position members)))
       :member {:id (ids/fn-slot-id supplied slot-id) :fn-id supplied :slot-id slot-id}
       :reads (mapv (fn [[scope path _]]
                      {:id (migration/derived-id :archived-sparse-lexical-forward id scope path)
                       :fn-id fn-id :scope-path scope :target-path path :expression-kind "projection"
                       :projection-scope-path [] :projection-path [slot-id] :value-present false})
                    (sort ports))})))


(defn- enclosing-site
  "Find the call to the sparse owner that contains this physical reader."
  [index owner destinations {:keys [scope-path target-path]}]
  (some (fn [n]
          (let [prefix (subvec scope-path 0 n)
                destination [(subvec scope-path n) target-path]]
            (when (and (destinations destination)
                       (= owner (get-in index [:by-id (peek prefix) :ref-fn-id])))
              [prefix destination])))
        (range 1 (count scope-path))))


(defn- relay
  [index claim {:keys [owner member reads]}]
  (let [destinations (set (map (juxt :scope-path :target-path) reads))
        groups (group-by #(some-> (enclosing-site index owner destinations %) first) (:reads claim))
        field (:slot-id member)]
    (reduce-kv
      (fn [result prefix entries]
        (if-not prefix
          (into result entries)
          (if (and (= (count entries) (count destinations))
                   (= destinations (set (map #(second (enclosing-site index owner destinations %)) entries)))
                   (apply = (map (juxt :projection-scope-path :projection-path) entries)))
            (conj result (assoc (first entries)
                                :id (migration/derived-id :archived-ordinary-lexical-reader (:writer claim) prefix [field])
                                :scope-path prefix :target-path [field]))
            (reduced nil))))
      [] groups)))


(defn- align
  [index claims]
  (let [sparse (filter :sparse? claims)]
    (mapv (fn [claim]
            (if (:sparse? claim)
              claim
              (reduce (fn [candidate public]
                        (if-let [rows (relay index candidate public)]
                          (assoc candidate :reads (vec (sort-by :id rows)))
                          (reduced nil)))
                      claim sparse)))
          claims)))


(defn- predicate-witness
  [graph owner alias-id allocation]
  (let [input-alias (get-in graph [:slot-map alias-id])
        name (some-> (:name input-alias) keyword)
        port (get-in graph [:slot-map pred-port])
        writer (get-in graph [:binding-by-fn-slot [owner pred-port]])]
    (when (and (= [every-id] (get-in graph [:fn-map owner :parent-ids]))
               name (= alias-id (ids/slot-id owner name)) (= pred-port (:source-slot-id input-alias))
               (uuid? (:type-fn-id port)) (= (:type-fn-id port) (:type-fn-id input-alias))
               (= allocation (:id writer)) (false? (:value-present writer))
               (not-any? some? (map writer [:ref-fn-id :resolver-fn-id :type-override-fn-id :org-id
                                            :required :terminal :list-append :list-closed]))
               (some #(= alias-id (:slot-id %)) (get-in graph [:fn-slots-by-fn owner]))
               (contains? (:accepted (surface/surface-names owner graph)) name))
      [owner alias-id name pred-port allocation (:type-fn-id input-alias)])))


(defn- predicate-plan
  [source plan history original stamps index owners]
  (let [[candidate & others]
        (for [owner owners
              :when (= [every-id] (get-in original [:fn-map owner :parent-ids]))
              member (get-in original [:fn-slots-by-fn owner])
              :let [input-alias (:slot-id member) slot (get-in original [:slot-map input-alias])]
              :when (= pred-port (:source-slot-id slot))]
          [owner input-alias])
        [owner input-alias] candidate
        id (when owner (ids/binding-id owner pred-port))
        raw (some #(when (= id (:id %)) %) (:binding source))
        stamp (when raw (ordinary/archived-writer-stamp stamps raw))
        witness (when stamp (predicate-witness original owner input-alias id))
        row (get-in index [:by-id id])
        kind :input-binding-version
        [version & more] (filter #(= id (:input-binding-id %)) (get-in plan [:additions kind]))
        fields [:fn-id :scope-path :target-path :expression-kind :value :value-present :ref-fn-id
                :projection-scope-path :projection-path :resolver-fn-id :required :terminal :type-override-fn-id]
        expected [owner [] [pred-port] nil nil false nil nil nil nil nil nil nil]
        restore #(assoc % :expression-kind "projection" :projection-scope-path [] :projection-path [input-alias])]
    (when (and (empty? others) witness
               (revisions/same-readers? history owner raw witness
                                        (fn [g _ _] (predicate-witness g owner input-alias id)))
               (= expected (mapv (or row {}) fields) (mapv (or version {}) fields))
               (= (mapv stamp [:id :branch-id :change-id :change-revision])
                  (mapv version [:id :branch-id :change-id :change-revision]))
               (empty? more) (not-any? version [:merge-edge-id :merge-source-version-id :merge-selected-version-id :deleted-at])
               (some #(= id (:id %)) (get-in plan [:additions :input-binding]))
               (some #(= input-alias (:slot-id %)) (get-in index [:members (get-in index [:fns owner :input-type-fn-id])])))
      (inputs/validate-row! (assoc index :bindings (:by-id index)) (restore row))
      (-> plan
          (update-in [:additions :input-binding] #(mapv (fn [r] (if (= id (:id r)) (restore r) r)) %))
          (update-in [:additions kind] #(mapv (fn [r] (if (= id (:input-binding-id r)) (restore r) r)) %))))))


(defn replay
  [source plan history]
  (if-not (and (:graph history) (some #(= picker (:id %)) (:fn source)))
    plan
    (try
      (let [index (ordinary/index-target source plan)
            original ((:graph history) (:latest history))
            owners (set (keys (:fns (view/collect-frozen picker index))))
            issues (set (keep #(when (= :cross-reference-input (:code %)) (:id %)) (:exceptions plan)))
            children (into #{} (mapcat :parent-ids) (:fn source))
            stamps {:branch (get-in source [:branch 0 :id]) :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
            uses (scoped/list-uses source (:by-id index) (into #{} (comp (filter :list-append) (map :id)) (:binding source))
                                   (:branch stamps))
            occupied (into #{} (map address) (vals (:by-id index)))
            claims (into [] (keep (fn [{:keys [id fn-id] :as writer}]
                                    (when (and (issues id) (owners fn-id) (not (children fn-id)))
                                      (or (ordinary/unary-hof-claim index history original stamps uses occupied writer)
                                          (sparse-forwarding-claim index history original stamps uses occupied writer)))))
                         (:binding source))
            aligned (align index claims)
            captures (ordinary/install-group
                       source plan aligned
                       (fn [candidate]
                         (let [storage (assoc candidate :bindings (:by-id candidate))]
                           (every? (fn [claim]
                                     (and (= (get-in index [:by-id (:writer claim)]) (get-in candidate [:by-id (:writer claim)]))
                                          (every? #(inputs/validate-row! storage %) (:reads claim))))
                                   aligned))))
            result (or captures plan)]
        (try
          (or (predicate-plan source result history original stamps index owners) result)
          (catch clojure.lang.ExceptionInfo error
            (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace)) result (throw error)))))
      (catch clojure.lang.ExceptionInfo error
        (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace)) plan (throw error))))))
