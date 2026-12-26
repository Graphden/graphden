(ns graphden.input.offline-execution-inputs
  "Replay the archived execution result and representation arguments at their physical readers."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-form-captures :as form-captures]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- argument-sites
  [graph owner argument caller]
  (let [field (ids/slot-id owner argument)
        entries (surface/surface-entries owner graph)
        named? (some #(= argument (:ext-name %)) entries)
        writer (when caller (get-in graph [:binding-by-fn-slot [caller field]]))
        caller? (and writer (some #{owner} (lookups/inheritance-chain* caller graph))
                     (= (:id writer) (ids/binding-id caller field))
                     (= [caller field false] ((juxt :fn-id :slot-id :value-present) writer))
                     (uuid? (:ref-fn-id writer))
                     (not-any? writer [:org-id :type-override-fn-id :resolver-fn-id :required
                                       :terminal :list-append :list-closed]))]
    (when (if caller (and caller? (empty? entries)) named?)
      (let [marker (Object.)
            args (if caller {argument marker}
                     (surface/translate-arguments entries {argument marker}))
            trace (routes/forwarding-origin-index graph owner args)
            sites (into #{} (comp (filter #(identical? marker (get-in % [:origin :value])))
                                  (map :reader)) (:reads trace))]
        (when (and (:complete? trace) (seq sites))
          {:writer writer :sites sites})))))


(defn- argument-rows
  [index list-uses owner field sites]
  (let [rows (into []
                   (keep (fn [{:keys [uses slot-id fn-id]}]
                           (let [[scope path] (scoped/replay-address list-uses [uses [slot-id]])]
                             (when (and (seq scope) (= fn-id (get-in index [:by-id (peek scope) :ref-fn-id])))
                               {:id (migration/derived-id :archived-execution-input-relay owner scope path)
                                :fn-id owner :scope-path scope :target-path path :expression-kind "projection"
                                :projection-scope-path [] :projection-path [field] :value-present false}))))
                   (sort-by (juxt :uses :slot-id :fn-id) sites))]
    (when (= (count sites) (count rows) (count (set (map :id rows))))
      rows)))


(defn- archived-argument
  [source history owner argument caller]
  (let [{:keys [graph births cuts latest]} history
        input-read #(argument-sites (graph %) owner argument caller)
        birth (births owner)
        [stamp & later] (filter #(= owner (:fn-id %)) (:fn-version source))]
    (when-let [original (when (and stamp birth (empty? later) (= birth (:change-revision stamp))
                                   (nil? (:deleted-at stamp)))
                          (input-read latest))]
      (when (every? #(= original (input-read %)) (subseq cuts >= birth < latest))
        (assoc original :stamp stamp)))))


(def ^:private take-id (ids/fn-id "core.collections" :take))
(def ^:private count-port (ids/slot-id take-id :count))
(def ^:private integer (ids/primitive-fn-id :int))


(defn- original-count-input
  [writer owner field graph]
  (let [name (keyword (:name field))
        entries (surface/surface-entries owner graph)
        reader (some #(when (and (= owner (:fn-id %)) (= (:id field) (:slot-id %))
                                 (empty? (:uses %)) (empty? (:callbacks %))) %)
                     (:readers (routes/supplied-reader-ownership graph owner name)))
        supplied #(surface/translate-arguments entries {name %})
        token (Object.)]
    (and (= [take-id] (get-in graph [:fn-map owner :parent-ids]))
         (empty? (get-in graph [:children-by-fn owner]))
         (= writer (get-in graph [:binding-by-fn-slot [owner count-port] :id]))
         (= (:id field) (lookups/effective-reader-slot-id owner count-port graph))
         reader
         (every? #(routes/archived-supplied-read? graph owner (supplied %) (:id field) % [] reader)
                 [token nil]))))


(defn- clamped-count
  [plan owner writer field stamp]
  (let [verify (ids/fn-id "core.logic" :ensure-type)
        maximum (ids/fn-id "core.arithmetic" :max)
        cons-id (ids/fn-id "core.collections" :cons)
        ref #(hash-map :expression-kind "ref" :ref-fn-id % :value-present false)
        value #(hash-map :expression-kind "value" :value % :value-present true)
        edge (fn [scope port data]
               (merge {:id (migration/derived-id :archived-signed-count-clamp writer scope port)
                       :fn-id owner :scope-path scope :target-path [port]}
                      data))
        max-row (edge [writer] (ids/slot-id verify :value) (ref maximum))
        max-scope [writer (:id max-row)]
        cons-row (edge max-scope (ids/slot-id maximum :nums) (ref cons-id))
        cons-scope (conj max-scope (:id cons-row))
        added [max-row cons-row
               (edge [writer] (ids/slot-id verify :type) (value [:refine :int [:>= 0]]))
               (edge cons-scope (ids/slot-id cons-id :coll) (value [0]))
               (edge cons-scope (ids/slot-id cons-id :item)
                     {:expression-kind "projection" :value-present false
                      :projection-scope-path [] :projection-path [field]})]
        rewrite (fn [id-key rows]
                  (mapv #(if (= writer (id-key %)) (merge (assoc % :type-override-fn-id nil) (ref verify)) %)
                        rows))]
    (-> plan
        (update-in [:additions :input-binding] #(into (rewrite :id %) added))
        (update-in [:additions :input-binding-version]
                   #(into (rewrite :input-binding-id %) (map (partial ordinary/projection-version stamp)) added))
        (update-in [:mapping :binding-origins] into
                   (map (fn [{:keys [id scope-path target-path]}] [[[owner scope-path] target-path] id])) added))))


(defn- replay-signed-count
  [source plan {:keys [graph cuts latest]} trusted stamps {:keys [id fn-id] :as writer}]
  (let [index (ordinary/index-target source plan)
        record (get-in index [:fns fn-id :input-type-fn-id])
        [field & more] (into [] (comp (map #(get-in index [:fields (:slot-id %)]))
                                      (filter #(= [count-port integer] ((juxt :source-slot-id :type-fn-id) %))))
                             (get-in index [:members record]))
        stamp (ordinary/archived-writer-stamp stamps writer)
        row (get-in index [:by-id id])]
    (if (and field (empty? more) stamp
             (= [fn-id [] [count-port] nil integer]
                (mapv row [:fn-id :scope-path :target-path :expression-kind :type-override-fn-id]))
             (every? #(original-count-input id fn-id field (graph %))
                     (conj (vec (subseq cuts >= (:change-revision stamp) < latest)) latest)))
      (try
        (let [candidate (clamped-count plan fn-id id (:id field) stamp)
              stored (ordinary/index-target source candidate)
              {:keys [analysis]} (compile/compile-stored (view/collect-frozen fn-id stored) fn-id trusted)
              limit (get-in analysis [:public-input :routes [(keyword (:name field))]])]
          (if (= [[[fn-id []] [(:id field)]] :int true] ((juxt :address :type :whole-bindable?) limit))
            candidate plan))
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan (throw error))))
      plan)))


(defn replay-signed-counts
  "Keep an archived signed take input. The native count is clamped at
   its read, where all nonpositive counts produce the same empty list."
  [source plan history trusted]
  (let [stamps {:branch (get-in source [:branch 0 :id])
                :writers (group-by :binding-id (:binding-version source))
                :functions (group-by :fn-id (:fn-version source))}
        candidates (filter #(and (= [count-port integer false nil]
                                    (mapv % [:slot-id :type-override-fn-id :value-present :ref-fn-id]))
                                 (not-any? % [:resolver-fn-id :required :terminal :list-append :list-closed]))
                           (:binding source))]
    (reduce #(replay-signed-count source %1 history trusted stamps %2) plan candidates)))


(defn- replay-argument
  [source plan history uses owner argument caller]
  (if-let [{:keys [sites stamp]} (archived-argument source history owner argument caller)]
    (let [index (ordinary/index-target source plan)
          field (ids/slot-id owner argument)
          input (get-in index [:fns owner :input-type-fn-id])
          rows (when (and (= (name argument) (get-in index [:fields field :name]))
                          (some #(= field (:slot-id %)) (get-in index [:members input])))
                 (argument-rows index uses owner field sites))
          candidate (reduce #(ordinary/append-archived-projection %1 index stamp %2) plan rows)]
      (if (= (count rows) (- (count (get-in candidate [:additions :input-binding]))
                             (count (get-in plan [:additions :input-binding]))))
        candidate plan))
    plan))


(defn- relay-record-uses
  [source plan index matches record body body-field field stamp]
  (let [record-prefix (fn [{:keys [id scope-path target-path projection-path projection-scope-path]}]
                        (when (and (= id (migration/derived-id :archived-execution-input-relay body scope-path target-path))
                                   (= projection-path [body-field]) (= [] projection-scope-path))
                          (some (fn [n]
                                  (when (= record (get-in index [:by-id (nth scope-path n) :ref-fn-id]))
                                    (subvec scope-path 0 (inc n)))) (range (count scope-path)))))
        groups (dissoc (group-by record-prefix (get-in index [:bindings body])) nil)]
    (when (and (seq groups)
               (every? (fn [[prefix rows]]
                         (= matches (into #{} (map (fn [{:keys [scope-path target-path]}]
                                                     [(subvec scope-path (count prefix)) target-path])) rows)))
                       groups))
      (let [old-ids (into #{} (map :id) (mapcat val groups))
            remove-old (fn [key rows] (into [] (remove (comp old-ids key)) rows))
            trimmed (-> plan
                        (update-in [:additions :input-binding] (partial remove-old :id))
                        (update-in [:additions :input-binding-version] (partial remove-old :input-binding-id))
                        (update-in [:mapping :binding-origins] #(into {} (remove (comp old-ids val)) %)))
            target (ordinary/index-target source trimmed)
            resolved (reduce (fn [current prefix]
                               (ordinary/append-archived-projection
                                 current target stamp
                                 {:id (migration/derived-id :archived-execution-record-use body prefix field)
                                  :fn-id body :scope-path prefix :target-path [field] :expression-kind "projection"
                                  :projection-scope-path [] :projection-path [body-field] :value-present false}))
                             trimmed (sort (keys groups)))]
        (when (= (count groups) (- (count (get-in resolved [:additions :input-binding]))
                                   (count (get-in trimmed [:additions :input-binding]))))
          resolved)))))


(defn- replay-record
  [source plan history uses trusted]
  (let [record (ids/fn-id "app.execution" :_er-record-trs)
        body (ids/fn-id "app.execution" :_er-body)
        result (ids/fn-id "app.execution" :_er-result)
        [writer & extra] (filter #(and (= record (:fn-id %)) (= result (:ref-fn-id %))) (:binding source))]
    (if-let [{:keys [sites stamp]} (when (and writer (empty? extra))
                                     (archived-argument source history record :exec nil))]
      (let [index (ordinary/index-target source plan)
            field (ids/slot-id result :exec)
            input (get-in index [:fns record :input-type-fn-id])
            body-field (ids/slot-id body :exec)
            owner-stamp (:stamp (archived-argument source history body :exec nil))
            members (get-in index [:members input])
            reads (when (and owner-stamp (uuid? input) (= 2 (count sites))
                             (every? #(= [result field :exec] ((juxt :fn-id :slot-id :name) %)) sites)
                             (not-any? #(= field (:slot-id %)) members)
                             (= ["exec" false] ((juxt :name :required) (get-in index [:fields field]))))
                    (argument-rows index uses record field sites))
            [capture] (when (seq reads)
                        (form-captures/unary-reference-claims source index history [writer]))
            installed (when capture
                        (let [argument {:owner record :public :exec :inputs #{:exec} :stamp stamp :name "exec"
                                        :position (inc (reduce max -1 (keep :position members)))
                                        :member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field
                                                 :input-default {:value nil}}
                                        :reads reads}]
                          (ordinary/install-group
                            source plan [capture argument]
                            (fn [target]
                              (try
                                (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen record target) record trusted)]
                                  (= [[:exec false]] (mapv (juxt :name :required-now?) (get-in analysis [:public-input :root :fields]))))
                                (catch clojure.lang.ExceptionInfo error
                                  (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
                                    (throw error))))))))]
        (or (when installed
              (relay-record-uses source installed index (set (map (juxt :scope-path :target-path) reads))
                                 record body body-field field owner-stamp))
            plan))
      plan)))


(defn replay
  "Retain the original supplied argument in every archived reader scope."
  [source plan history trusted]
  (if (:graph history)
    (let [index (ordinary/index-target source plan)
          uses (scoped/list-uses source (:by-id index) (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
                                 (get-in source [:branch 0 :id]))
          repr (ids/fn-id "app.reprs" :render-value-repr)
          caller (ids/fn-id "app.execution" :_er-repr-hiccup)
          relayed (reduce (fn [current [owner argument caller]]
                            (replay-argument source current history uses owner argument caller))
                          plan [[(ids/fn-id "app.execution" :_er-body) :exec nil]
                                [(ids/fn-id "app.execution" :get-execution) :id nil]
                                [(ids/fn-id "app.execution" :recent-failures) :limit nil]
                                [repr :fn-id caller]
                                [repr :value caller]])]
      (replay-record source relayed history uses trusted))
    plan))


(defn- only
  [[one & more]]
  (when-not more one))


(defn- replay-row-return
  [source plan trusted prepared outcome checked-owner prepare]
  (let [execution (partial ids/fn-id "app.execution")
        parent (execution :_execute-fn-row)
        field (ids/slot-id (execution :_execute-apply) :fn-row)
        writer-id (ids/binding-id outcome field)
        writer (only (filter #(= writer-id (:id %)) (:binding source)))
        child (:ref-fn-id writer)
        returned (get-in prepared [:name->id :nullable-fn-row-shape])
        definitions (filterv #(contains? #{outcome parent child} (:fn-id %)) (:fn-defs prepared))
        [branch & more] (:branch source)
        origins (get-in plan [:mapping :return-type-origins])]
    (if (and (uuid? child) (uuid? returned) (= 3 (count definitions))
             (= [outcome field] ((juxt :fn-id :slot-id) writer))
             (nil? (:org-id writer)) (nil? (origins child))
             branch (empty? more) (nil? (:base-branch-id branch)) (empty? (:branch-merge source)))
      (let [parsed (parse/parse-prepared-module (assoc prepared :fn-defs definitions))
            parsed-writer (only (filter #(= writer-id (:id %)) parsed))
            parsed-parent (only (filter #(= parent (:id %)) parsed))
            parsed-child (only (filter #(= child (:id %)) parsed))
            index (ordinary/index-target source plan)
            lineage (get-in index [:fns child :parent-ids])
            versions (group-by :fn-id (:fn-version source))
            [outer parent-version child-version type-version] (mapv (comp only versions) [outcome parent child returned])
            event (only (filter #(= writer-id (:binding-id %)) (:binding-version source)))
            stamps (juxt :branch-id :change-id :change-revision)
            same-event? (and (every? some? [outer parent-version child-version type-version event])
                             (every? (comp nil? :deleted-at) [outer parent-version child-version type-version event])
                             (= (:id branch) (:branch-id event))
                             (apply = (map stamps [outer parent-version child-version type-version event])))
            row (get-in index [:by-id writer-id])
            fields [:id :fn-id :slot-id :ref-fn-id]]
        (if (and same-event?
                 (= [parent] lineage (:parent-ids parsed-child))
                 (= [outcome [] [field] child "ref"]
                    ((juxt :fn-id :scope-path :target-path :ref-fn-id :expression-kind) row))
                 (= returned (:return-type-fn-id parsed-parent) (:return-type-fn-id parent-version)
                    (get-in index [:fns parent :return-type-fn-id]))
                 (nil? (get-in index [:fns child :return-type-fn-id]))
                 (nil? (:return-type-fn-id child-version))
                 (= (mapv writer fields) (mapv parsed-writer fields))
                 (= child (:ref-fn-id event))
                 (some #(= child (:id %)) (get-in plan [:changes :fn]))
                 (some #(= (:id child-version) (:id %)) (get-in plan [:changes :fn-version])))
          (let [linked (assoc-in index [:fns child :return-type-fn-id] returned)
                {:keys [analysis]} (prepare (view/collect-frozen checked-owner linked) checked-owner trusted)
                attach (fn [id rows] (mapv #(cond-> % (= id (:id %)) (assoc :return-type-fn-id returned)) rows))]
            (if (= :checked (:status analysis))
              (-> plan
                  (update-in [:changes :fn] (partial attach child))
                  (update-in [:changes :fn-version] (partial attach (:id child-version)))
                  (assoc-in [:mapping :return-type-origins child]
                            {:source-type-fn-id nil :target-type-fn-id returned :source-versions {(:id child-version) nil}}))
              plan))
          plan))
      plan)))


(defn replay-preview-row-return
  "Keep the declared fn row returned by the archived preview wrapper."
  [source plan trusted prepared]
  (let [preview (ids/fn-id "app.editor" :_pv-outcome)]
    (replay-row-return source plan trusted prepared preview preview compile/compile-stored)))


(defn replay-mcp-row-return
  "Recover the declared fn row used in the original MCP execute fallback."
  [source plan trusted prepared]
  (let [owner (ids/fn-id "app.mcp" :_mcp-exec-run)
        field (ids/slot-id (ids/fn-id "core.logic" :if) :else)
        edge (only (filter #(= [owner field] ((juxt :fn-id :slot-id) %)) (:binding source)))
        stamp (ordinary/archived-writer-stamp
                {:branch (get-in source [:branch 0 :id])
                 :writers (group-by :binding-id (:binding-version source))
                 :functions (group-by :fn-id (:fn-version source))} edge)
        fx (ids/fn-id "app.execution" :_execute-apply)
        child (:ref-fn-id edge)
        body (only (filter #(= child (:id %)) (:fn source)))
        declarations (get prepared :fn-defs)
        published (only (filter #(= owner (:fn-id %)) declarations))
        branch-name (get-in published [:args :else])
        branch-id (get-in prepared [:name->id branch-name])]
    (if (and stamp (= :if (:parent published)) (= child branch-id)
             (= [fx] (:parent-ids body)) (nil? (:org-id body)))
      (try
        (replay-row-return source plan trusted prepared child owner compile/analyze-stored)
        (catch clojure.lang.ExceptionInfo error
          (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))


(defn installed-signed-count
  "Replay an unchanged signed count at its actual binding event in an installed package."
  [{:keys [graph root histories target projected timeline origins]} plan owner limit]
  (let [field (get-in target [:fields limit])
        {:keys [id] :as writer} (get-in graph [:binding-by-fn-slot [owner count-port]])
        stamp (when id (ordinary/archived-writer-stamp {:branch root :writers (:binding histories) :functions (:fn histories)} writer))]
    (when (and stamp (= [count-port integer] ((juxt :source-slot-id :type-fn-id) field))
               (= [count-port integer false nil] (mapv writer [:slot-id :type-override-fn-id :value-present :ref-fn-id]))
               (not-any? writer [:resolver-fn-id :required :terminal :list-append :list-closed])
               (= id (origins [[owner []] [count-port]]))
               (migration/same-edn? (migration/path-binding {} writer false) (get-in target [:by-id id]))
               (migration/same-edn? [(migration/path-binding {} stamp true)] (projected id))
               (every? #(original-count-input id owner field %) [graph ((:graph @timeline) (:created-at stamp))]))
      (clamped-count plan owner id limit stamp))))
