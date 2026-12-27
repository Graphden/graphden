(ns graphden.input.pinned-list
  "Prepare concrete list fragments from a pinned, parent-ordered v2 module."
  (:require
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.list-records :as list-records]
    [graphden.input.list-signature :as signature]
    [graphden.input.migration :as migration]
    [graphden.input.module :as module]
    [graphden.input.native-context :as native-context]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- reject!
  []
  (throw (ex-info "Unsupported pinned list declaration" {:type :package-error/primitive-admission})))


(defn- fragment-source?
  [field definition]
  (let [form (get-in definition [:bind field])]
    (and (every? #{:name :parent :bind :description} (keys definition))
         (simple-keyword? (:parent definition)) (= #{field} (set (keys (:bind definition))))
         (vector? form) (= :list-builder (first form))
         (every? #(and (vector? %) (= :value (first %))) (get-in form [1 :items])))))


(defn- parse-one
  [source root field slot entries definition]
  (let [authored (assoc definition :namespace (:namespace source))
        id (ids/fn-id (:namespace source) (:name authored))
        parent (get entries (:parent authored))
        _ (when-not (or (= id root) (and parent (fragment-source? field definition))) (reject!))
        rows (if (= id root)
               (module/unique-records (parse/base-declaration-records authored (:input authored) {}))
               [(parse/composed-declaration-record authored [(get-in parent [:parsed :fn-id])] nil)])
        context (assoc (if parent
                         (native-context/child (first rows) (:parsed parent))
                         (native-context/native authored rows {}))
                       :list-history {[slot] (get-in parent [:trace :fragments] [])})
        parsed (first (:definitions (module/parse-module-v2 (assoc source :fns [definition]) {:context-for (constantly context)})))
        trace (get-in parsed [:list-builders [slot]])]
    (when (and parent (nil? trace)) (reject!))
    {:authored authored :parsed parsed :rows rows :trace trace}))


(defn- retain-list-type
  [slot list-id builders row]
  ;; Pin the constructor receipt and both sides of the list edge together.
  (let [sequence-id (ids/primitive-fn-id :sequence)]
    (cond
      (and (= :fn (:kind row)) (contains? builders (:id row)))
      (if (= sequence-id (:return-type-fn-id row))
        (assoc row :return-type-fn-id list-id :constraint (builders (:id row)))
        (reject!))
      (and (= :slot (:kind row))
           (or (= slot (:id row)) (some #(= (:id row) (ids/slot-id % :tail)) (keys builders))))
      (if (= sequence-id (:type-fn-id row)) (assoc row :type-fn-id list-id) (reject!))
      :else row)))


(defn prepare
  "The first declaration supplies one concrete list argument to a native ABI.
   Descendants can add literal fragments to a previously declared parent."
  [{:keys [fns] :as source} root contract]
  (let [[base & children] fns
        [field type] (first contract)
        element (when (vector? type) (second type))]
    (when-not (and (map? contract) (= 1 (count contract)) (simple-keyword? field)
                   (= [:list element] type) (contains? #{:numeric :int :bool :text :keyword} element)
                   (= (:input base) {field {:type type :required true}})
                   (contains? #{:numeric :int :bool :text :keyword} (:return-type base))
                   (every? #{:name :description :input :return-type} (keys base))
                   (= root (ids/fn-id (:namespace source) (:name base))) (seq children)
                   (every? (comp simple-keyword? :name) fns) (= (count fns) (count (set (map :name fns)))))
      (reject!))
    (let [slot (ids/slot-id root field)
          entries (reduce (fn [result d] (assoc result (:name d) (parse-one source root field slot result d))) {} fns)
          definitions (mapv (comp :parsed entries :name) fns)
          traces (mapv (comp :trace entries :name) children)
          generated (into {} (map (fn [trace]
                                    (let [owner (:owner-id (peek (:fragments trace)))
                                          entry (signature/entry owner {} trace)]
                                      [(get-in entry [:owner :id]) entry]))) traces)
          list-id (migration/derived-id :list-type element)
          receipts (into {} (for [trace traces
                                  :let [fragment (peek (:fragments trace))]]
                              [(:builder-id fragment) (receipt/receipt fragment (ids/primitive-fn-id element) list-id type)]))
          pin (partial retain-list-type slot list-id receipts)
          records (module/unique-records
                    (concat (mapcat :declaration-records definitions) (mapcat :bindings definitions)
                            (mapcat list-records/authored-records traces)))
          rows (into [{:kind :fn :id list-id :parent-ids [] :element-fn-id (ids/primitive-fn-id element)}]
                     (map pin) records)]
      {:definitions definitions :records rows :list-type-id list-id
       :generated (update-vals generated #(-> % (update :owner pin)
                                              (update :declaration-records (partial mapv pin))))})))
