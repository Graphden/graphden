(ns graphden.input.map-positional-projections
  "Materialize nested positional readers at their native map call site."
  (:require
    [graphden.input.analysis :as analysis]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.migration :as migration]
    [graphden.input.rows :as rows]
    [graphden.input.source-callback-cells :as callback-cells]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(def ^:private map-id (ids/fn-id "core.hof" :map))
(def ^:private function-slot (ids/slot-id map-id :func))
(def ^:private if-id (ids/fn-id "core.logic" :if))


(defn- conditional-map
  [{:keys [context options]} {:keys [fn-id id ref-fn-id target-path scope-path expression-kind] :as row}]
  (when (and (= [function-slot] target-path) (empty? scope-path) (= "ref" expression-kind)
             (= id (ids/binding-id fn-id function-slot))
             (= map-id (get-in options [:implementations fn-id :base-fn-id]))
             (= if-id (get-in options [:implementations ref-fn-id :base-fn-id])))
    (let [item (ids/slot-id ref-fn-id :item)
          fallback (get-in context [:bindings (ids/binding-id ref-fn-id (ids/slot-id if-id :else))])
          branches (mapv #(get-in context [:bindings (ids/binding-id ref-fn-id (ids/slot-id if-id %))]) [:test :then])]
      (when (and (= "projection" (:expression-kind fallback)) (= [item] (:projection-path fallback))
                 (empty? (:scope-path fallback)) (empty? (:projection-scope-path fallback))
                 (every? #(and (= ref-fn-id (:fn-id %)) (= "ref" (:expression-kind %)) (empty? (:scope-path %))
                               (get-in context [:fields (ids/slot-id (:ref-fn-id %) :item)])) branches))
        {:call row :item item :branches (into {} (map (juxt :id :ref-fn-id)) branches)}))))


(defn- target-names
  [sites]
  (into {} (map (fn [{:keys [target value-path parameter]}] [(first (second target)) (or parameter (peek value-path))])) sites))


(defn- projection
  [context graph owner call-id item branches {:keys [target value-path]}]
  (let [[[root path] [field :as fields]] target
        child (get branches (second path))
        declared (get-in graph [:scopes path :configured-contract])
        local (when declared (descriptor/find-node declared fields))
        id (migration/derived-id :forwarded-field owner path field)]
    (when (and (= [:item] value-path) (= root owner) (= 2 (count path)) (= call-id (first path)) child
               (= [field] fields) (= field (ids/slot-id child :item)) (= :item (:name local))
               (contains? #{:text [:union :null :text]} (:type local))
               (nil? (get-in graph [:public-input :bindings target])) (nil? (get-in context [:bindings id])))
      (rows/normalize {:kind :input-binding :fn-id owner :org-id (get-in context [:fns owner :org-id])
                       :id id :scope-path path :target-path fields :expression-kind "projection" :value-present false
                       :projection-scope-path [call-id] :projection-path [item]}))))


(defn- install-use
  [{:keys [context options] :as frozen} prepared roots {:keys [call item branches]}]
  (let [{owner :fn-id id :id callback :ref-fn-id} call
        address [[owner []] [function-slot]]
        graph (analysis/analyze-effective-input context owner options)
        {:keys [parameters call-sites captures external-captures callable-type]} (get-in graph [:closures address])
        direct {:target [[owner [id]] [item]] :parameter :item :value-path []}
        extra (filterv #(= [:item] (:value-path %)) external-captures)
        remaining (vec (remove (set extra) external-captures))
        native (get-in graph [:scopes [] :signature-source])
        elem (get (types/fn-args callable-type) :item)]
    (if-not (and (= :checked (:status graph)) (= [direct] call-sites) (= [:item] parameters) (empty? captures)
                 (= map-id (:base-fn-id native) (get-in native [:root-entry :fn-id]))
                 (= '["core.hof" :map {:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} [:list b] #{}]
                    ((juxt :namespace :name :args :return :effects) (:root-entry native)))
                 (= {:func [function-slot] :coll [(ids/slot-id map-id :coll)]} (:argument-paths native))
                 (= :text elem) (= [:list elem] (get-in graph [:scopes [] :signature :resolved-bindings :coll :type]))
                 (= 2 (count extra) (count (set (map :target extra)))))
      frozen
      (let [original ((readers/callback-readers prepared owner roots) function-slot callback id)
            writes (mapv (partial projection context graph owner id item branches) extra)
            positional (merge (target-names [direct]) (target-names extra))]
        (if-not (and (= 3 (count positional)) (= parameters (:parameters original))
                     (= positional (:positional original)) (= (target-names remaining) (:captured original))
                     (every? some? writes))
          frozen
          (let [installed (update context :bindings into (map (juxt :id identity)) writes)
                checked (analysis/analyze-effective-input installed owner options)
                result (get-in checked [:closures address])]
            (if (and (= :checked (:status checked)) (= call-sites (:call-sites result))
                     (= parameters (:parameters result)) (= captures (:captures result))
                     (= remaining (:external-captures result)) (= callable-type (:callable-type result))
                     (= (get-in graph [:scopes [] :signature :return]) (get-in checked [:scopes [] :signature :return]))
                     (= [:list elem] (get-in checked [:scopes [] :signature :resolved-bindings :coll :type]))
                     (every? (fn [{:keys [id scope-path target-path projection-scope-path projection-path]}]
                               (let [bound (get-in checked [:scopes scope-path :bindings [[owner scope-path] target-path]])]
                                 (and (= id (:binding-id bound)) (= owner (:origin-fn-id bound))
                                      (= {:kind :projection :scope [owner projection-scope-path] :path projection-path}
                                         (:expression bound))))) writes))
              (-> frozen (assoc :context installed) (update :positional-projections (fnil into []) writes))
              frozen)))))))


(defn install
  "Persist ordinary V2 projection rows under verified native map owners.
   Each caller keeps its own rows. The referenced callback retains its public input."
  [frozen prepared roots]
  (reduce #(install-use %1 prepared roots %2) frozen (keep (partial conditional-map frozen) (vals (get-in frozen [:context :bindings])))))


(defn install-callbacks
  "Supplement a completed source freeze, never an omitted proof baseline."
  [frozen prepared roots]
  (callback-cells/install frozen prepared roots))


(defn completed-dependencies
  "Use already certified dependencies while analyzing an omitted owner.
   Recompute ordinary rows from the dependency's original ABI and compare
   them to the complete source product before exposing them in this context."
  [frozen prepared roots products owner]
  (let [visible (get-in frozen [:context :fns])
        rows (into {} (comp (mapcat :rows) (filter #(and (visible (:fn-id %)) (not= owner (:fn-id %)))) (map (juxt :id identity)))
                   (vals (dissoc products owner)))
        owners (into #{} (map :fn-id) (vals rows))]
    (if (seq rows)
      (let [checked (callback-cells/install frozen prepared roots owners)
            found (into {} (comp (filter #(owners (:fn-id %))) (map (juxt :id identity))) (:positional-projections checked))]
        (if (= found rows) checked frozen))
      frozen)))


(defn potential-owner?
  ([prepared source] (potential-owner? prepared source {}))
  ([prepared source roots]
   (or (callback-cells/potential-owner? prepared source roots)
       (boolean
         (some (fn [form]
                 (when (map? form)
                   (let [function (get-in form [:args :func])
                         callback (get-in prepared [:defs-by-name function])]
                     (and (keyword? function) (= map-id (get-in prepared [:name->id (:parent form)]))
                          (= if-id (get-in prepared [:name->id (:parent callback)]))
                          (= {:as :item} (get-in callback [:args :else]))
                          (every? (fn [branch]
                                    (let [reader (get-in callback [:args branch])
                                          child (get-in prepared [:defs-by-name reader])
                                          native (get-in prepared [:defs-by-name (:parent child)])]
                                      (some (fn [[field spec]]
                                              (and (= {:as :item} spec)
                                                   (contains? #{:text :nullable-text [:union :null :text]}
                                                              (get-in native [:args field :type]))))
                                            (:args child))))
                                  [:test :then])))))
               (tree-seq #(or (vector? %) (and (map? %) (map? (:args %))))
                         #(if (vector? %) % (vals (:args %))) source))))))


(defn replay
  [frozen expected installed]
  (let [visible (get-in frozen [:context :fns])
        relevant (fn [rows] (into {} (comp (filter #(contains? visible (:fn-id %))) (map (juxt :id identity))) rows))
        required (relevant (mapcat :rows (vals expected)))
        supplied (relevant (vals installed))]
    (when-not (= required supplied)
      (throw (ex-info "Verified map positional source is required" {:type :input/source-snapshot :code :generated-positional-source-required})))
    (reduce-kv (fn [result id row]
                 (when (contains? (get-in result [:context :bindings]) id)
                   (throw (ex-info "Positional source replaces an existing binding" {:type :input/source-snapshot :code :generated-positional-source-conflict})))
                 (assoc-in result [:context :bindings id] row)) frozen supplied)))
