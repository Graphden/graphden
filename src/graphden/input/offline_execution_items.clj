(ns graphden.input.offline-execution-items
  "Recover the archived argument-item capture and check each grouping key before use."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.offline-types :as offline-types]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private execution (partial ids/fn-id "app.execution"))
(def ^:private group-id (execution :_execution-items-by-arg))
(def ^:private getter (execution :_execution-item-arg-id))
(def ^:private callback (execution :_execution-checked-key))
(def ^:private item (ids/slot-id getter :item))
(def ^:private group-by-id (ids/fn-id "core.hof" :group-by))
(def ^:private key-id (ids/binding-id group-id (ids/slot-id group-by-id :key-fn)))
(def ^:private get-id (ids/fn-id "core.collections" :get))
(def ^:private groups [:map :uuid [:list [:map :keyword :any]]])
(def ^:private address (juxt (juxt :fn-id :scope-path) :target-path))


(defn- only
  [[one & more]]
  (when-not more one))


(defn- original-readers
  [graph owner writer]
  (let [trace (routes/reference-reader-index graph owner writer {})]
    (when (:complete? trace)
      (into #{} (comp (filter #(= (:id writer) (:binding-id (key %)))) (mapcat val))
            (:readers-by-origin trace)))))


(defn- grouping-stamp
  [source {:keys [fns bindings by-id]} writer branch]
  (let [rows (filter #(or (= (:id writer) (:id %)) (#{getter group-id} (:fn-id %))) (:binding source))
        stamps {:branch branch :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        stamp (ordinary/archived-writer-stamp stamps (only (filter #(= key-id (:id %)) rows)))
        at (fn [id root name] (by-id (ids/binding-id id (ids/slot-id root name))))
        literal? (fn [name v] (= ["value" true v] ((juxt :expression-kind :value-present :value) (at getter get-id name))))]
    (when (and stamp (= 6 (count rows))
               (= [key-id] (into [] (keep #(when (= getter (:ref-fn-id %)) (:id %))) (:binding source)))
               (= [group-by-id] (:parent-ids (fns group-id)))
               (= [get-id] (:parent-ids (fns getter)))
               (= ["item"] (:lambda-params (fns getter)))
               (= 2 (count (bindings group-id))) (= 3 (count (bindings getter)))
               (= getter (:ref-fn-id (by-id key-id)))
               (= (execution :_execution-item-rows) (:ref-fn-id (at group-id group-by-id :coll)))
               (= ["projection" [] [item]] ((juxt :expression-kind :projection-scope-path :projection-path)
                                            (at getter get-id :coll)))
               (literal? :key :execution-arg-id) (literal? :default nil)
               (every? (fn [{:keys [id fn-id slot-id ref-fn-id] :as row}]
                         (and (= (select-keys stamp [:change-id :change-revision])
                                 (select-keys (ordinary/archived-writer-stamp stamps row) [:change-id :change-revision]))
                              (= [fn-id [] [slot-id] ref-fn-id] ((juxt :fn-id :scope-path :target-path :ref-fn-id) (by-id id)))))
                       rows))
      stamp)))


(defn- captures
  [source index history {:keys [container producer argument type readers] local-callback :callback}]
  (let [{:keys [by-id bindings fns fields]} index
        owner (:ref-fn-id (by-id (ids/binding-id (execution container)
                                                 (ids/slot-id (ids/fn-id "core.collections" :vec) :coll))))
        writer (only (filter #(= (execution producer) (:ref-fn-id %)) (bindings owner)))
        [field :as path] (:target-path writer)
        old (filterv #(and (= "projection" (:expression-kind %))
                           (= path (:target-path %) (:projection-path %)))
                     (bindings (execution :get-execution-handler)))
        graph (when writer ((:graph history) (:latest history)))
        raw (get-in graph [:binding-by-fn-slot [owner field]])
        archived (when raw (original-readers graph owner raw))
        list-uses (when (seq archived)
                    (scoped/list-uses source by-id (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                      (get-in source [:branch 0 :id])))
        expected (into {}
                       (map (fn [{:keys [uses slot-id] :as reader}]
                              [(scoped/replay-address list-uses [uses [slot-id]]) reader]))
                       archived)
        relocate (fn [row]
                   (let [prefix (:projection-scope-path row)
                         uses (vec (drop (count prefix) (:scope-path row)))
                         reader (:ref-fn-id (by-id (peek uses)))
                         original (expected [uses path])]
                     (when (and owner reader (= owner (:ref-fn-id (by-id (peek prefix))))
                                (= (:scope-path row) (into prefix uses))
                                (= reader (:fn-id original)) (= argument (:name original))
                                (= [[owner (ids/slot-id (ids/fn-id "core.hof" :map) :func)
                                     (execution local-callback) (first (:uses original))]] (:callbacks original))
                                (not-any? #(= [uses path] ((juxt :scope-path :target-path) %)) (bindings owner))
                                (= type (:type (descriptor/find-node (descriptor/resolve-contract (view/collect-frozen reader index) reader)
                                                                     path))))
                       {:old row
                        :moved (assoc row :fn-id owner :scope-path uses :projection-scope-path [])
                        :reader original})))
        moved (mapv relocate old)]
    (when (and writer (= readers (count old)) (every? some? moved) (= [field] path)
               (= [(name argument) (ids/primitive-fn-id :jsonb) (ids/slot-id get-id :coll)]
                  ((juxt :name :type-fn-id :source-slot-id) (fields field)))
               (= (:id writer) (:id raw))
               (= readers (count archived) (count expected))
               (= archived (set (map :reader moved)))
               (revisions/same-readers? history owner raw archived original-readers))
      {:rows moved :writer writer :field field :type type :record (:input-type-fn-id (fns owner))})))


(defn- checked-key
  [index stamp]
  (let [record (migration/input-type-record {:id callback})
        base (ids/fn-id "core.logic" :ensure-type)
        declaration {:id callback :name "_execution-checked-key" :parent-ids [base] :input-type-fn-id (:id record)
                     :lambda-params ["item"] :namespace-id (get-in index [:fns getter :namespace-id])}
        v (ids/slot-id base :value) k (ids/slot-id base :type)
        fetch {:id (ids/binding-id callback v) :fn-id callback :scope-path [] :target-path [v]
               :expression-kind "ref" :ref-fn-id getter :value-present false}
        literal {:id (ids/binding-id callback k) :fn-id callback :scope-path [] :target-path [k]
                 :expression-kind "value" :value :uuid :value-present true}
        relay {:id (migration/derived-id :execution-key-argument callback item) :fn-id callback :scope-path [(:id fetch)]
               :target-path [item] :projection-path [item] :projection-scope-path [] :value-present false :expression-kind "projection"}
        membership {:id (ids/fn-slot-id (:id record) item) :fn-id (:id record) :slot-id item :position 0}
        version (fn [foreign row]
                  (assoc (merge (select-keys stamp [:branch-id :change-id :change-revision :created-at :author-id :author-label])
                                (dissoc row :namespace-id :parent-ids :org-id))
                         foreign (:id row) :id (migration/derived-id :execution-key-version foreign (:id row) (:id stamp))))]
    {:fn [record declaration] :fn-version (mapv (partial version :fn-id) [record declaration])
     :fn-slot [membership] :fn-slot-version [(version :fn-slot-id membership)]
     :input-binding [fetch literal relay]
     :input-binding-version (mapv (partial ordinary/projection-version stamp) [fetch literal relay])}))


(defn- with-key
  [target extra]
  (-> target
      (update :fns into (map (juxt :id identity)) (:fn extra))
      (update :members merge (group-by :fn-id (:fn-slot extra)))
      (update :bindings merge (group-by :fn-id (:input-binding extra)))
      (update :by-id into (map (juxt :id identity)) (:input-binding extra))))


(defn- vacant-key?
  [{:keys [source origins target projected member-events]} extra]
  (let [ids (map :id (mapcat val extra))
        reserved (set ids)]
    (and (= (count ids) (count reserved))
         (not-any? #(or (get-in target [:fns %]) (get-in target [:by-id %])
                        (projected %) (member-events %)) ids)
         (not-any? #(reserved (:id %))
                   (mapcat source [:fn :fn-version :fn-slot :fn-slot-version :binding :binding-version]))
         (not-any? #(origins (address %)) (:input-binding extra)))))


(defn installed-key
  "A package frame can restore the capture directly at its map callback.
   In that case the handler has no projection to move. Prove the original
   grouping revision separately and reuse the same checked key adapter."
  [{:keys [target root source histories origins projected] :as ctx} candidate add-frame matches?]
  (let [key-row (get-in target [:by-id key-id])
        writer (only (filter #(= group-id (:ref-fn-id %)) (:binding source)))]
    (when (and writer (= getter (:ref-fn-id key-row)) (= key-id (get origins (address key-row)))
               (not (get-in target [:fns callback])))
      (when-let [stamp (grouping-stamp source target writer root)]
        (when (and (= [stamp] (get-in histories [:binding key-id]))
                   (migration/same-edn? [(migration/path-binding {} stamp true)] (projected key-id)))
          (let [extra (checked-key target stamp)
                index (with-key target extra)
                edit {:ref-fn-id callback}
                adjusted (add-frame index {:owner group-id :input (get-in target [:fns group-id :input-type-fn-id])
                                           :edits {key-id edit}})]
            (when (vacant-key? ctx extra)
              (when-let [frame (candidate (assoc ctx :target adjusted) group-id)]
                (let [updated (assoc-in frame [:edits key-id] edit)
                      trial (add-frame index updated)]
                  (when (and (empty? (:edits frame)) (every? #(matches? trial %) [group-id getter callback]))
                    {:owner group-id :frame updated :extra extra :target index}))))))))))


(defn install-key
  [plan {:keys [extra]}]
  (-> plan
      (update :additions #(merge-with into % extra))
      (assoc-in [:mapping :input-types (:id (first (:fn extra)))] callback)
      (update-in [:mapping :binding-origins] (fnil into {}) (map (juxt address :id) (:input-binding extra)))))


(defn- install
  [plan index stamp {:keys [old moved field record]}]
  (let [extra (checked-key index stamp)
        origins (get-in plan [:mapping :binding-origins])
        rows (conj (:input-binding extra) moved)
        change (fn [id row]
                 (condp = (id row)
                   key-id (assoc row :ref-fn-id callback)
                   (:id old) (merge row (select-keys moved [:fn-id :scope-path :projection-scope-path]))
                   row))
        changed #{key-id (:id old)}
        versions (filter #(changed (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))]
    (when (and record (= (:id old) (origins (address old)))
               (not-any? #(origins (address %)) rows)
               (not-any? #((:by-id index) (:id %)) (:input-binding extra))
               (not-any? #((:fns index) (:id %)) (:fn extra))
               (= (zipmap changed [1 1]) (frequencies (map :input-binding-id versions)))
               (every? (fn [version]
                         (let [row (dissoc (get-in index [:by-id (:input-binding-id version)]) :org-id :id)]
                           (and (= (:change-id stamp) (:change-id version))
                                (= row (select-keys version (keys row)))))) versions))
      (let [result (-> plan
                       (offline-types/attach-aliases {field {:type groups :physical (ids/primitive-fn-id :jsonb)
                                                             :declared-input? true}}
                                                     {:fields-only? true :field-member? #(= record (:fn-id %))})
                       (update-in [:additions :input-binding] #(mapv (partial change :id) %))
                       (update-in [:additions :input-binding-version] #(mapv (partial change :input-binding-id) %))
                       (assoc-in [:mapping :binding-origins] (assoc (dissoc origins (address old)) (address moved) (:id moved)))
                       (install-key {:extra extra}))
            changed-rows (conj rows (change :id (get-in index [:by-id key-id])))
            checked (assoc index :bindings (into (:by-id index) (map (juxt :id identity)) changed-rows)
                           :members (merge (:members index) (group-by :fn-id (:fn-slot extra)))
                           :fns (into (:fns index) (map (juxt :id identity)) (:fn extra)))]
        (doseq [row changed-rows]
          (inputs/validate-row! checked row))
        result))))


(defn replay
  [source plan history]
  (let [index (ordinary/index-target source plan)]
    (or (when (and (get-in index [:by-id key-id]) (not (get-in index [:fns callback])))
          (when-let [claim (captures source index history {:container :_execution-args :producer :_execution-items-by-arg
                                                           :callback :_execution-arg :argument :items-by-arg :type groups :readers 1})]
            (when-let [stamp (grouping-stamp source index (:writer claim) (:id (only (:branch source))))]
              (install plan index stamp (merge claim (first (:rows claim)))))))
        plan)))


(defn- install-dictionaries
  [plan index stamp claims]
  (let [rows (mapcat :rows claims)
        moved (into {} (map (comp (juxt :id identity) :moved)) rows)
        origins (get-in plan [:mapping :binding-origins])
        record (:record (first claims))
        update-row (fn [id row] (merge row (select-keys (moved (id row)) [:fn-id :scope-path :projection-scope-path])))
        originals (set (map (comp address :old) rows))
        versions (filter #(contains? moved (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
        generation (juxt :branch-id :change-id :change-revision)]
    (when (and (uuid? record) (every? #(= record (:record %)) claims)
               (= (count rows) (count moved) (count versions))
               (every? (fn [{:keys [old moved]}]
                         (and (= (:id old) (origins (address old))) (nil? (origins (address moved)))))
                       rows)
               (every? (fn [version]
                         (let [row (dissoc (get-in index [:by-id (:input-binding-id version)]) :org-id :id)]
                           (and (= (generation stamp) (generation version))
                                (= row (select-keys version (keys row)))))) versions))
      (-> plan
          (offline-types/attach-aliases (into {} (map (fn [{:keys [field type]}]
                                                        [field {:type type :physical (ids/primitive-fn-id :jsonb)
                                                                :declared-input? true}])) claims)
                                        {:fields-only? true :field-member? #(= record (:fn-id %))})
          (update-in [:additions :input-binding] #(mapv (partial update-row :id) %))
          (update-in [:additions :input-binding-version] #(mapv (partial update-row :input-binding-id) %))
          (assoc-in [:mapping :binding-origins]
                    (into (apply dissoc origins originals) (map (juxt address :id)) (vals moved)))))))


(defn replay-dictionaries
  "Retain the typed UUID dictionaries and their original local readers in stored child execution summaries."
  [source plan history trusted]
  (let [index (ordinary/index-target source plan)
        shape (fn [producer argument value readers]
                {:container :_execution-children :callback :_execution-child
                 :producer producer :argument argument :type [:map :uuid [:union :null value]] :readers readers})
        claims (mapv #(captures source index history %)
                     [(shape :_execution-fn-ids :fn-ids :uuid 2)
                      (shape :_execution-fn-names :fn-names :text 1)])
        provenance {:branch (:id (only (:branch source))) :writers (group-by :binding-id (:binding-version source))
                    :functions (group-by :fn-id (:fn-version source))}
        stamps (mapv (fn [{:keys [writer]}]
                       (when-let [raw (some #(when (= (:id writer) (:id %)) %) (:binding source))]
                         (ordinary/archived-writer-stamp provenance raw)))
                     claims)]
    (try
      (if-let [candidate (when (and (every? some? claims) (every? some? stamps)
                                    (apply = (map (juxt :branch-id :change-id :change-revision) stamps)))
                           (install-dictionaries plan index (first stamps) claims))]
        (let [target (ordinary/index-target source candidate)
              stored (assoc target :bindings (:by-id target))
              root (ids/fn-id "app.routes" :partial-execute-result)]
          (doseq [row (map :moved (mapcat :rows claims))]
            (inputs/validate-row! stored row))
          (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen root target) root trusted)]
            (if (= [:items] (mapv :name (get-in analysis [:public-input :root :fields]))) candidate plan)))
        plan)
      (catch clojure.lang.ExceptionInfo error
        (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
          plan
          (throw error))))))


(defn- omitted-port?
  [graph owner writer children port]
  (let [hiccup (ids/fn-id "web.html" :hiccup)
        field (ids/slot-id hiccup port)
        items (group-by :id (get-in graph [:items-by-binding writer]))
        entries (surface/surface-entries owner graph)
        names (:names (surface/surface-names owner graph))
        child? (fn [[edge child]]
                 (and (uuid? child) (= child (:ref-fn-id (only (items edge))))
                      (= [hiccup] (get-in graph [:fn-map child :parent-ids]))
                      (nil? (get-in graph [:binding-by-fn-slot [child field]]))))
        absent? (fn [sample]
                  (let [args (surface/translate-arguments entries sample)
                        trace (routes/forwarding-origin-index graph owner args)
                        reads (group-by (comp :uses :reader) (filter #(= field (get-in % [:reader :slot-id])) (:reads trace)))]
                    (and (:complete? trace)
                         (every? (fn [[edge child]]
                                   (let [{:keys [reader origin]} (only (reads [edge]))]
                                     (and (= child (:fn-id reader)) (empty? (:callbacks reader))
                                          (= :absent (:kind origin))
                                          (= #{field} (routes/native-reader-slots graph reader)))))
                                 children))))]
    (and (seq children) (not-any? #{port} names)
         (every? child? children)
         (every? absent? (cons {} (map #(zipmap names (repeat %)) [nil false (Object.)]))))))


(defn omitted-child-attrs?
  "Check attribute omission at each physical list occurrence. A parent
   with its own attributes must never pass them to these children."
  [graph owner writer children]
  (omitted-port? graph owner writer children :attrs))


(defn- direct-children
  [graph owner edge hiccup field]
  (into {}
        (keep (fn [{:keys [id ref-fn-id]}]
                (when (and (= [hiccup] (get-in graph [:fn-map ref-fn-id :parent-ids]))
                           (nil? (get-in graph [:binding-by-fn-slot [ref-fn-id field]])))
                  [id ref-fn-id])))
        (when (= edge (get-in graph [:binding-by-fn-slot [owner field] :id]))
          (get-in graph [:items-by-binding edge]))))


(defn- empty-child
  [owner edge field operand]
  {:id (migration/derived-id :empty-hiccup-children owner edge operand)
   :fn-id owner :scope-path [edge operand] :target-path [field]
   :expression-kind "value" :value-present true :value []})


(defn- stable-child?
  [{:keys [timeline] :as ctx} owner edge field hiccup [operand child] start]
  (let [cuts (revisions/closure-cuts ctx #{owner child})
        at (:graph @timeline)]
    (and start (cuts start)
         (every? (fn [cut]
                   (let [g (at cut)]
                     (and (= [hiccup] (get-in g [:fn-map owner :parent-ids]))
                          (= child (get (direct-children g owner edge hiccup field) operand))
                          (not (contains? (:accepted (surface/surface-names owner g)) :children)))))
                 (subseq cuts >= start)))))


(defn empty-children
  "Close only the optional children of a direct tag in an installed list.
   Keep the tag's own public input unchanged when it is called separately."
  [{:keys [graph target projected installed original origins timeline histories root] :as ctx}
   owner trusted item-stamp]
  (let [hiccup (ids/fn-id "web.html" :hiccup)
        field (ids/slot-id hiccup :children)
        signature (get-in trusted [hiccup :signature])
        writer (get-in graph [:binding-by-fn-slot [owner field]])
        edge (:id writer)]
    (when (and (= [hiccup] (get-in graph [:fn-map owner :parent-ids])) (:list-append writer)
               (= [hiccup :hiccup #{}] ((juxt :fn-id :name :effects) signature))
               (= [:list (:return signature)] (get-in signature [:args :children]))
               (= [field false] ((juxt :field-id :required) (get-in signature [:physical-abi :arguments :children])))
               (revisions/historical-event root (projected edge))
               (= edge (origins [[owner []] [field]])))
      (let [children (direct-children graph owner edge hiccup field)
            known (conj (set (vals children)) owner)
            rows (mapv (partial empty-child owner edge field) (sort (keys children)))
            stamps (into {} (map (fn [r] [(:id r) (item-stamp rows (peek (:scope-path r)))])) rows)
            builder (get-in target [:by-id edge :ref-fn-id])]
        (when (and (seq rows) (uuid? builder)
                   (every? #(and ((:reader-isolated? @timeline) %) (installed %)
                                 (migration/same-edn? (installed %) (original %))) known)
                   (every? (fn [{:keys [id scope-path]}]
                             (let [operand (peek scope-path)
                                   stamp (stamps id)
                                   event (some #(when (= (:id stamp) (:id %)) %) (get-in histories [:item operand]))]
                               (and event (revisions/historical-event root [event])
                                    (= edge (:binding-id event))
                                    (= builder (:fn-id stamp))
                                    (= (children operand) (:ref-fn-id event) (:ref-fn-id stamp))
                                    (stable-child? ctx owner edge field hiccup [operand (children operand)] (:created-at stamp))
                                    (not (projected id)) (not (origins [[owner scope-path] [field]]))))) rows)
                   (omitted-port? graph owner edge children :children))
          {:owner owner :input (get-in target [:fns owner :input-type-fn-id])
           :routes rows :adapter-stamps stamps})))))


(defn- omitted-code-attrs
  [graph owner writer]
  (let [hiccup (ids/fn-id "web.html" :hiccup)
        tag (ids/slot-id hiccup :tag)
        attrs (ids/slot-id hiccup :attrs)
        local-item (first (sort-by :position (get-in graph [:items-by-binding (:id writer)])))
        child (:ref-fn-id local-item)
        child-tag (get-in graph [:binding-by-fn-slot [child tag]])]
    (when (and (= [true "code"] ((juxt :value-present :value) child-tag))
               (= #{:item} (:accepted (surface/surface-names owner graph)))
               (let [position (:position local-item)] (and (integer? position) (zero? position))) (uuid? (:id local-item))
               (omitted-child-attrs? graph owner (:id writer) {(:id local-item) child}))
      {:child child :item (:id local-item) :attrs attrs})))


(defn replay-code-attrs
  "Keep the original omission of attributes on a downstream child's code element."
  [source plan history]
  (if-let [graph (when (:graph history) ((:graph history) (:latest history)))]
    (let [owner (execution :_er-child-row)
          field (ids/slot-id (ids/fn-id "web.html" :hiccup) :children)
          writer (get-in graph [:binding-by-fn-slot [owner field]])
          provenance {:branch (:id (only (:branch source))) :writers (group-by :binding-id (:binding-version source))
                      :functions (group-by :fn-id (:fn-version source))}
          stamp (when writer (ordinary/archived-writer-stamp provenance writer))
          proof (when (and stamp (:list-append writer)) (omitted-code-attrs graph owner writer))]
      (if (and proof (revisions/same-readers? history owner writer proof omitted-code-attrs))
        (let [{:keys [child attrs] local-item :item} proof
              index (ordinary/index-target source plan)
              uses (scoped/list-uses source (:by-id index) #{(:id writer)} (:branch provenance))
              [scope path] (scoped/replay-address uses [[local-item] [attrs]])]
          (if (= child (get-in index [:by-id (peek scope) :ref-fn-id]))
            (ordinary/append-archived-projection plan index stamp
                                                 {:id (migration/derived-id :archived-child-code-attrs local-item)
                                                  :fn-id owner :scope-path scope :target-path path
                                                  :expression-kind "value" :value-present true :value nil})
            plan))
        plan))
    plan))


(defn checked-key-port?
  "The generated UUID check wraps the original grouping callback. Its
   only argument must still reach the getter through the same item port."
  [{:keys [functions rows members source-rows]} edge original target field]
  (when (and (= key-id edge) (= getter original) (= callback target) (= item field)
             (uuid? (get-in functions [getter :namespace-id]))
             (= [group-id getter] ((juxt :fn-id :ref-fn-id) (get source-rows edge))))
    (let [expected (checked-key {:fns functions} {})
          input (:id (first (:fn expected)))
          payload #(dissoc % :author-id :author-label)
          installed #(= %1 (payload (%2 (:id %1))))]
      (and (= (assoc (payload (migration/path-binding {} (source-rows edge) false)) :ref-fn-id callback)
              (payload (rows edge)))
           (every? #(installed % functions) (:fn expected))
           (= (:fn-slot expected) (mapv payload (members input)))
           (every? #(installed % rows) (:input-binding expected))
           (= (count (:input-binding expected)) (count (filter #(= callback (:fn-id %)) (vals rows))))))))
