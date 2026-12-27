(ns graphden.input.offline-identity-lists
  "Restore an unversioned list reference only after checking both the
   item and the caller against their original public inputs."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.compile :as compile]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-records :as records]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-inputs :as public]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn- checked
  [target trusted owner]
  (let [analysis (:analysis (compile/compile-stored (view/collect-frozen owner target) owner trusted))]
    (when (= :checked (:status analysis)) analysis)))


(defn- unchanged?
  [entries analysis]
  (let [fields (get-in analysis [:public-input :root :fields])]
    (and analysis (every? #(= :input-field (:kind %)) fields)
         (= (mapv :ext-name entries) (mapv :name fields))
         (= (mapv (comp not :optional?) entries) (mapv :required fields)))))


(defn- item-read
  "A reference can inherit the parent's computed argument instead of
   reading the caller's original input. Forward the raw value explicitly."
  [owner edge item entry label analysis]
  (let [port (:slot-id entry)
        path [edge (:id item)]
        [link & others] (filter #(= (:id item) (:via %)) (:input-routes analysis))]
    (when (and (:optional? entry) (= (:public-name label) (name (:ext-name entry)))
               (empty? others) (= :dependency-input (:role link))
               (= [[owner path] [port]] (:from link))
               (= [[owner []] [port]] (:source link))
               (= [(first (:scope-path label))]
                  (mapv :binding-id (filter #(= (:source link) (:from %)) (:dependencies analysis)))))
      {:id (migration/derived-id :public-list-read owner path port)
       :fn-id owner :scope-path path :target-path [port]
       :expression-kind "projection" :value-present false :public-root true
       :projection-scope-path (:scope-path label) :projection-path (:target-path label)})))


(defn- install
  [plan edge additions]
  (let [input (:input-binding additions)
        address (juxt (juxt :fn-id :scope-path) :target-path)]
    (-> plan
        (update-in [:additions :input-binding] #(filterv (fn [x] (not= edge (:id x))) %))
        (update :additions #(merge-with into % additions))
        (update-in [:mapping :binding-origins] (fnil into {}) (map (juxt address :id)) input)
        (update :exceptions #(filterv (fn [issue]
                                        (not= [:list-constructor-history-required edge]
                                              ((juxt :code :id) issue))) %)))))


(defn- candidate
  [{:keys [graph domains trusted target]} plan binding item]
  (let [{owner :fn-id edge :id slot :slot-id} binding
        ref-id (:ref-fn-id item)
        field (get-in domains [:fields slot])
        entries (surface/public-free-entries owner graph)
        parameters (surface/public-free-entries ref-id graph)
        [entry & more] entries
        [parameter & extra] parameters]
    (when (and (:canonical? field) (types/list-type? (:type field))
               (= (:type-id field) (get-in target [:fields slot :type-fn-id]))
               entry (:optional? entry) (empty? more) (empty? extra)
               (not-any? :captured? (concat entries parameters))
               (= [(:ext-name entry)] (:names (surface/surface-names owner graph)))
               (= (mapv :ext-name parameters) (:names (surface/surface-names ref-id graph)))
               (unchanged? parameters (checked target trusted ref-id)))
      (let [fragment (builder/resolved-fragment binding [item])
            rows (records/materialize-chain [fragment] field (:names domains))
            additions (update-vals (group-by :kind rows) #(mapv (fn [row] (dissoc row :kind)) %))
            trial (-> target
                      (update :fns into (map (juxt :id identity)) (:fn additions))
                      (update :fields into (map (juxt :id identity)) (:slot additions))
                      (update :members merge (group-by :fn-id (:fn-slot additions)))
                      (update :bindings merge (group-by :fn-id (:input-binding additions)))
                      (update :by-id into (map (juxt :id identity)) (:input-binding additions)))
            analysis (checked trial trusted owner)
            [label & others] (public/labels owner {(:slot-id entry) (:ext-name entry)} analysis)
            reader (when (and parameter label) (item-read owner edge item parameter label analysis))
            routes (cond-> [label] reader (conj reader))]
        (when (and label (empty? others) (or (not parameter) reader)
                   (unchanged? entries (checked (update-in trial [:bindings owner] into routes) trusted owner)))
          (install plan edge (update additions :input-binding into routes)))))))


(def ^:private map-id (ids/fn-id "core.hof" :map))
(def ^:private upper (ids/fn-id "core.strings" :str-upper))
(def ^:private split (ids/fn-id "core.strings" :str-split))
(def ^:private stringify (ids/fn-id "core.strings" :to-str))


(defn- stringify-operand
  "Keep the original item and its reference together under a pure text conversion."
  [item row]
  (when (and (= [(:id item) (:ref-fn-id item) [] "ref"]
                (mapv row [:id :ref-fn-id :scope-path :expression-kind]))
             (not-any? some? (map row [:type-override-fn-id :resolver-fn-id :org-id :value])))
    (let [id (migration/derived-id :stringified-list-item (:id row))]
      [(assoc row :id id :ref-fn-id stringify)
       (assoc row :scope-path [id] :target-path [(ids/slot-id stringify :value)])])))


(defn- string-map
  "An unversioned map of str-upper over a single split result used the
   vector's printed form. Convert the vector once, without flattening it."
  [{:keys [graph domains trusted target]} plan binding item callback]
  (let [{owner :fn-id edge :id slot :slot-id} binding
        child (:ref-fn-id item)
        callback-row (get-in target [:by-id (:id callback)])
        field (get-in domains [:fields slot])
        entries (surface/public-free-entries owner graph)
        limit (ids/slot-id split :limit)
        signature #(select-keys (get-in trusted [% :signature]) [:args :return :effects])]
    (when (and (= [map-id] (get-in graph [:fn-map owner :parent-ids]) (get-in target [:fns owner :parent-ids]))
               (= [split] (get-in graph [:fn-map child :parent-ids]) (get-in target [:fns child :parent-ids]))
               (= (ids/slot-id map-id :coll) slot)
               (= (:type-id field) (get-in target [:fields slot :type-fn-id]))
               (= '[:union :null [:list a]] (:type field))
               (= [owner (ids/slot-id map-id :func) upper] (mapv callback [:fn-id :slot-id :ref-fn-id]))
               (= [owner [] [(:slot-id callback)] "ref" upper]
                  (mapv callback-row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
               (not-any? some? (map callback [:org-id :type-override-fn-id :resolver-fn-id :value]))
               (= {:args {:string :text} :return :text :effects #{}} (signature upper))
               (= '{:args {:value a} :return :text :effects #{}} (signature stringify))
               (= {:args {:string :text :separator :text :limit [:union :int :null]} :return [:list :text] :effects #{}}
                  (signature split))
               (= '{:args {:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]}
                    :return [:list b] :effects #{}} (signature map-id))
               (= [[limit :limit true]] (mapv (juxt :slot-id :ext-name :optional?) entries))
               (= [:limit] (:names (surface/surface-names owner graph)))
               (unchanged? entries (checked target trusted child)))
      (let [rows (records/materialize-chain [(builder/resolved-fragment binding [item])] field (:names domains))
            additions (update-vals (group-by :kind rows) #(mapv (fn [row] (dissoc row :kind)) %))
            [root operand & extra] (:input-binding additions)]
        (when-let [[convert original] (and (empty? extra) (= edge (:id root)) (stringify-operand item operand))]
          (let [trial (-> target
                          (update :fns into (map (juxt :id identity)) (:fn additions))
                          (update :fields into (map (juxt :id identity)) (:slot additions))
                          (update :members merge (group-by :fn-id (:fn-slot additions)))
                          (assoc-in [:bindings owner] [callback-row root])
                          (assoc-in [:bindings (:fn-id operand)] [convert original])
                          (update :by-id into (map (juxt :id identity) [root convert original])))
                [label & more] (public/labels owner {limit :limit} (checked trial trusted owner))]
            (when (and label (empty? more) (= [edge (:id convert) (:id item)] (:scope-path label))
                       (unchanged? entries (checked (update-in trial [:bindings owner] conj label) trusted owner)))
              (install plan edge (assoc additions :input-binding [root convert original label])))))))))


(defn- recover
  [{:keys [graph versioned called target] :as ctx} plan edge]
  (let [{owner :fn-id} (get-in target [:by-id edge])
        bindings (get-in graph [:bindings-by-fn owner])
        binding (first (filter #(= edge (:id %)) bindings))
        [callback & remaining] (remove #{binding} bindings)
        [item & others] (get-in graph [:items-by-binding edge])
        ref-id (:ref-fn-id item)]
    (if (and (uuid? owner) (uuid? ref-id) (not= owner ref-id) (not (called owner))
             (get-in graph [:fn-map owner]) (get-in graph [:fn-map ref-id])
             (= owner (:fn-id binding)) (uuid? (:id item)) (= edge (:binding-id item))
             (not-any? versioned [owner ref-id]) (= edge (:id binding)) (:list-append binding)
             (empty? remaining) (empty? others) (= 0 (:position item))
             (= (frequencies (map :id bindings)) (frequencies (map :id (get-in target [:bindings owner]))))
             (not-any? #(or (:org-id %) (:lambda-params %) (:branch-local? %))
                       [binding item (get-in graph [:fn-map owner]) (get-in graph [:fn-map ref-id])]))
      (try
        (or (if callback
              (string-map ctx plan binding item callback)
              (candidate ctx plan binding item)) plan)
        (catch clojure.lang.ExceptionInfo error
          (if (#{"input" "types" "compile"} (some-> error ex-data :type namespace))
            plan
            (throw error))))
      plan)))


(defn replay
  "No version is created for a graph stored entirely as identity rows.
   A versioned owner, operand or reference needs ordinary history replay."
  [source plan domains trusted]
  (let [pending (into #{} (keep #(when (and (= :list-constructor-history-required (:code %)) (uuid? (:id %))) (:id %))) (:exceptions plan))
        edges (when (seq pending)
                (sort (remove (into (set (map :binding-id (:binding-version source)))
                                    (map :binding-id) (:binding-list-item-version source)) pending)))]
    (if-let [live (and (seq edges) (revisions/live-root source))]
      (let [root (:id (first (remove :base-branch-id (:branch source))))
            versioned (set (map :fn-id (concat (:fn-version source) (:binding-version source) (:fn-slot-version source))))
            called (into (set (mapcat :parent-ids (concat (:fn source) (:fn-version source))))
                         (mapcat (juxt :ref-fn-id :resolver-fn-id))
                         (concat (:binding source) (:binding-list-item source) (:binding-version source)
                                 (:binding-list-item-version source)))
            graph (lookups/build-lookups {:fns (:fn live) :slots (:slot live) :fn-slots (:fn-slot live)
                                          :bindings (:binding live) :list-items (:binding-list-item live)})]
        (if-let [resolved (revisions/structured-root source plan root)]
          (reduce (partial recover {:target (ordinary/index-target resolved {}) :trusted trusted
                                    :versioned versioned :called called :domains domains :graph graph})
                  plan edges)
          plan))
      plan)))
