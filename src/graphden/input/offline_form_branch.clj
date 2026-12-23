(ns graphden.input.offline-form-branch
  "Expose the positional index of the form branch predicate. The branch list
   stays on its typed lookup, supplied independently by the enclosing search."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private predicate (ids/fn-id "app.forms" :_render-branch-fits?))
(def ^:private lookup (ids/fn-id "app.forms" :_render-indexed-branch))
(def ^:private active (ids/fn-id "app.forms" :_render-active))


(defn- proposal
  [idx graph uses original _]
  (let [reader (fn [k]
                 (let [site (one (original #(:readers (routes/supplied-reader-ownership graph predicate k))))]
                   (scoped/replay-address uses [(:uses site) [(:slot-id site)]])))
        [via target :as index] (reader :branch-index)
        [scope branches] (reader :branches)
        field (one target)
        input (get-in idx [:fns predicate :input-type-fn-id])
        caller (:ref-fn-id (paths/local-row idx active (paths/slot idx active "value")))
        edge (one (filter #(= predicate (:ref-fn-id %)) (get-in idx [:bindings caller])))
        capture (one (filter #(and (= (into [(:id edge)] via) (:scope-path %))
                                   (= branches (:target-path %))) (get-in idx [:bindings caller])))]
    (prove! (and (= ["branch-index"] (get-in graph [:fn-map predicate :lambda-params])
                    (get-in idx [:fns predicate :lambda-params]))
                 (= via scope) (= lookup (get-in idx [:by-id (peek via) :ref-fn-id]))
                 (= field (paths/slot idx lookup "branch-index"))
                 (= branches [(paths/slot idx lookup "branches")])
                 (callback/exact-projection-fallback? [] branches capture)))
    [{:callers [caller active]
      :changes [{:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field)
                          :position (inc (apply max (map :position (get-in idx [:members input]))))}
                 :rows [(paths/project predicate field index)]}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {predicate true} :observe-at proposal :version-kind :form-branch-index
                   :labels [:current-value :type-expr :value :branch-index]}))


(def ^:private mapper (ids/fn-id "core.hof" :map))
(def ^:private getter (ids/fn-id "core.collections" :get))
(def ^:private assertion (ids/fn-id "core.logic" :assert-some))


(defn- local
  [target owner native field]
  (let [[row & more] (filter #(and (= [] (:scope-path %))
                                   (= [(ids/slot-id native field)] (:target-path %)))
                             (get-in target [:bindings owner]))]
    (when (empty? more) row)))


(defn render-groups
  "Locate the actual mapped option builders and the leaf fallback in the installed graph."
  [target]
  (let [option (fn [item]
                 (let [callback (ids/fn-id "app.forms" item)
                       [row & more] (filter #(= callback (:ref-fn-id %)) (vals (:by-id target)))
                       owner (:fn-id row)]
                   (when (and owner (empty? more) (= row (local target owner mapper :func))
                              (= [mapper] (get-in target [:fns owner :parent-ids])))
                     owner)))
        build (ids/fn-id "app.forms" :_form-build-leaf)
        fallback (:ref-fn-id (local target build (ids/fn-id "core.logic" :if) :else))]
    [[(option :_render-option)]
     [(option :_control-option) fallback (ids/fn-id "app.forms" :_render-leaf)]]))


(defn- guarded-enum
  "The map callback runs only for a member returned by the same enum.
   A nil enum yields the empty default and never forces the assertion."
  [{:keys [target projected root histories list-paths] :as ctx} {:keys [owner members routes] :as frame} approved?]
  (let [enum (ids/fn-id "app.forms" :_control-enum)
        [writer & more] (filter #(= enum (:ref-fn-id %)) (get-in target [:bindings owner]))
        id (:id writer)
        callback (local target owner mapper :func)
        collection (:ref-fn-id (local target owner mapper :coll))
        source (local target collection getter :coll)
        key-row (local target collection getter :key)
        fallback (local target collection getter :default)
        stamp (revisions/single-root-event root (projected id))
        guard (migration/derived-id :archived-guarded-capture id)
        check {:id guard :fn-id owner :scope-path [] :target-path (:target-path writer)
               :expression-kind "ref" :value-present false :ref-fn-id assertion}
        edit {:scope-path [guard] :target-path [(ids/slot-id assertion :value)]}
        change (juxt :change-id :change-revision)]
    (when (and writer callback key-row fallback (empty? more) (empty? (:scope-path writer))
               (= "ref" (:expression-kind writer) (:expression-kind source))
               (= [getter] (get-in target [:fns collection :parent-ids])) (= enum (:ref-fn-id source))
               (= ["value" true :members] (mapv key-row [:expression-kind :value-present :value]))
               (= ["value" true []] (mapv fallback [:expression-kind :value-present :value]))
               (every? approved? [collection enum (ids/fn-id "app.forms" :_form-enum)])
               (= (mapv :slot-id members) (:target-path writer)) (= 1 (count members))
               (seq routes) (every? #(and (= (:id callback) (first (:scope-path %)))
                                          (= "projection" (:expression-kind %))
                                          (= [] (:projection-scope-path %))
                                          (= (:target-path writer) (:projection-path %))) routes)
               (:change-revision stamp) (= id (:input-binding-id stamp))
               (every? #(= (change stamp) (change (revisions/single-root-event root (projected (:id %)))))
                       [callback source key-row fallback])
               (not (or (get-in target [:by-id guard]) (projected guard) (get-in histories [:binding guard])
                        (get @list-paths id)))
               (not-any? #(some #{id} (concat (:scope-path %) (:projection-scope-path %))) (vals (:by-id target))))
      (let [event (ordinary/projection-version stamp check)]
        {:context (-> ctx
                      (assoc-in [:projected guard] [event])
                      (assoc :list-paths (delay (assoc @list-paths id {:path [guard id]}))))
         :writer id :guard guard :event event
         :frame (-> frame
                    (assoc-in [:edits id] edit)
                    (update :routes conj check)
                    (assoc-in [:adapter-stamps guard] stamp))}))))


(defn prepare-render
  "Carry every reader through the inserted nullable check at its original revision."
  [ctx [first-frame & others :as frames] approved?]
  (if (empty? others)
    [ctx frames]
    (when-let [{:keys [context writer guard event frame]} (guarded-enum ctx first-frame approved?)]
      (let [expand (fn [path] (into [] (mapcat #(if (= writer %) [guard writer] [%])) path))
            adjust (fn [row]
                     (cond-> (update row :scope-path expand)
                       (:projection-scope-path row) (update :projection-scope-path expand)))
            move (fn [f] (-> f (update :routes #(mapv adjust %)) (assoc-in [:steps guard] event)))]
        [context (into [frame] (map move) others)]))))


(defn- replace-rows
  [reference owner rows]
  (let [old (get-in reference [:bindings owner])]
    (-> reference
        (assoc-in [:bindings owner] rows)
        (update :by-id #(into (apply dissoc % (map :id old)) (map (juxt :id identity)) rows)))))


(defn- append-port
  [reference owner id slot]
  (let [input (get-in reference [:fns owner :input-type-fn-id])
        members (get-in reference [:members input])
        position (inc (reduce max -1 (keep :position members)))]
    (when (and input (not-any? #(or (= slot (:slot-id %)) (= id (:id %))) members))
      (update-in reference [:members input] conj {:fn-id input :slot-id slot :id id :position position}))))


(defn- deferred-control
  "Keep the control call after the two index arguments without renumbering
   the inherited control field. The package frame verifies the lexical move."
  [reference {:keys [fn-id id target-path] :as control}]
  (let [slot (migration/derived-id :lexical-field id)
        member (migration/derived-id :lexical-member id)
        field (get-in reference [:fields (first target-path)])
        relay {:id (migration/derived-id :render-control id) :fn-id fn-id :scope-path [] :target-path target-path
               :expression-kind "projection" :projection-scope-path [] :projection-path [slot] :value-present false}
        rows (get-in reference [:bindings fn-id])]
    (when (and (= 1 (count target-path)) (:type-fn-id field) (not (get-in reference [:fields slot]))
               (= target-path (get-in reference [:by-id id :target-path]))
               (= (:ref-fn-id control) (get-in reference [:by-id id :ref-fn-id])))
      (-> reference
          (assoc-in [:fields slot] {:id slot :name (str "$lexical-" id)
                                    :type-fn-id (:type-fn-id field) :required false})
          (replace-rows fn-id (conj (mapv #(cond-> % (= id (:id %)) (assoc :target-path [slot])) rows) relay))
          (append-port fn-id member slot)))))


(defn- path-readers
  "Replace the duplicated type annotations by the original typed field.
   The six physical reads must coincide with the caller's projections."
  [{:keys [graph list-paths]} owner slot]
  (let [sites (:readers (routes/supplied-reader-ownership graph owner :form-path))]
    (when (and (seq sites) (some #(= slot (:slot-id %)) sites)
               (every? #(empty? (:callbacks %)) sites))
      (into #{} (map #(scoped/replay-address @list-paths [(:uses %) [(:slot-id %)]])) sites))))


(defn- relay-path
  [{:keys [target] :as ctx} reference owner caller prefix writer guard]
  (let [[row & others] (filter #(and (:type-override-fn-id %) (nil? (:expression-kind %)))
                               (get-in target [:bindings owner]))
        id (:id row)
        [slot :as path] (:target-path row)
        routes (get-in reference [:bindings owner])
        copies (sort-by :scope-path (filter #(= path (:target-path %)) routes))
        readers (when slot (path-readers ctx owner slot))
        typed (sort (keep (fn [[via field]] (when (= path field) via)) readers))
        expected (map-indexed (fn [n via]
                                (cond-> (assoc row :scope-path via)
                                  (pos? n) (assoc :id (migration/derived-id :scoped-annotation id via)))) typed)
        clean #(into {} (remove (comp nil? val)) (dissoc % :author-id :author-label :description))
        calls (get-in reference [:bindings caller])
        relays (filter #(= path (:projection-path %)) calls)
        wanted (set (map (fn [[via field]] [(into prefix via) field]) readers))
        project (fn [[via field]]
                  {:id (migration/derived-id :annotated-input-projection id via (first field))
                   :fn-id owner :scope-path via :target-path field :value-present false
                   :expression-kind "projection" :projection-scope-path [] :projection-path path})
        expand (fn [r] (update r :scope-path #(into [] (mapcat (fn [x] (if (= writer x) [guard x] [x]))) %)))
        relay {:id (migration/derived-id :branch-form-path caller prefix)
               :fn-id caller :scope-path prefix :target-path path :expression-kind "projection"
               :value-present false :projection-scope-path [] :projection-path path}]
    (when (and row (empty? others) (= [] (:scope-path row)) (= 1 (count path)) (seq readers)
               (= "form-path" (get-in target [:fields slot :name]))
               (= (:type-override-fn-id row) (get-in target [:fields slot :type-fn-id]) (ids/primitive-fn-id :text))
               (= (map clean expected) (map clean copies))
               (= (count wanted) (count relays))
               (= wanted (set (map (juxt :scope-path :target-path) relays)))
               (every? #(and (= [] (:projection-scope-path %)) (= "projection" (:expression-kind %))) relays))
      (let [carried (mapv expand (remove (set copies) routes))]
        (-> reference
            (replace-rows owner (into (conj carried (clean row)) (map project) (sort readers)))
            (replace-rows caller (conj (filterv (complement (set relays)) calls) relay))
            (append-port owner (migration/derived-id :annotated-input-member owner slot) slot))))))


(defn union-proposal
  "Recover the installed union renderer only after its option guard exists."
  [{:keys [target stock list-paths] :as ctx}]
  (let [branch (ids/fn-id "app.forms" :_render-branch)
        [edge & more] (filter #(= branch (:ref-fn-id %)) (vals (:by-id target)))
        caller (:fn-id edge)
        control (local target branch (ids/fn-id "app.forms" :_form-union-branch) :control)
        owner (:ref-fn-id control)
        [_ [options]] (render-groups target)
        [enum & duplicate] (filter #(= (ids/fn-id "app.forms" :_control-enum) (:ref-fn-id %))
                                   (get-in target [:bindings options]))
        writer (:id enum)
        guard (migration/derived-id :archived-guarded-capture writer)]
    (when (and owner edge (empty? more) (= edge (local target caller mapper :func))
               (= [mapper] (get-in target [:fns caller :parent-ids]))
               (= [(ids/fn-id "app.forms" :_form-build-leaf)] (get-in target [:fns owner :parent-ids]))
               writer (empty? duplicate) (= [guard] (:scope-path enum))
               (= assertion (get-in target [:by-id guard :ref-fn-id])))
      (when-let [ordered (deferred-control stock control)]
        (when-let [adjusted (relay-path ctx ordered owner caller [(:id edge) (:id control)] writer guard)]
          [(assoc ctx :stock adjusted :list-paths (delay (assoc @list-paths writer {:path [guard writer]})))
           [owner branch caller (ids/fn-id "app.forms" :_render-union)]])))))
