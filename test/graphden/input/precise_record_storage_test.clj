(ns ^:serial graphden.input.precise-record-storage-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.format :as format]
    [graphden.input.source :as source]
    [graphden.input.source-context :as source-context]
    [graphden.input.source-named-types :as named]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.input.stored-named-types-test :as fixture]
    [graphden.packages.records.field-history :as history]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(use-fixtures :each (fn [run]
                      (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
                                types/*type-aliases-override* (atom {})] (run))))


(deftest response-builder-headers-retain-their-physical-type-and-prior-receipt
  (let [field (ids/slot-id (ids/fn-id "core.system" :_ring-response--w-headers) :headers)
        source (ids/slot-id (ids/fn-id "core.collections" :assoc) :value)
        text-map (ids/fn-id "core.refinements" :text-map)
        old-token [history/tag (str field)]
        old-domain [:union :null [:map [:union :keyword :text] :text]]
        domain [:union :null [:map :any :any]]
        physical (ids/primitive-fn-id :any)
        resolve-type {:text-map text-map domain physical}
        slot (history/immutable-slot {:kind :slot :id field :type-fn-id physical :source-slot-id source} resolve-type)]
    (is (= text-map (:type-fn-id slot)))
    (is (= (conj old-token 2) (history/token slot)))
    (is (= old-domain (history/logical-body (history/resolve-token old-token))))
    (is (= domain (history/logical-body (history/resolve-token (history/token slot)))))))


(deftest response-record-keeps-the-authored-header-revision
  (let [field (ids/slot-id (ids/fn-id "core.system" :ring-response-shape) :headers)
        text-map (ids/fn-id "core.refinements" :text-map)
        revisions [[[:union :null [:map [:union :keyword :text] :text]] [history/tag (str field)]]
                   [[:union :null [:map :any :any]] [history/tag (str field) 2]]]]
    (doseq [[domain token] revisions]
      (let [rows (parse/parse-fn-def {:namespace "core.system" :name :ring-response-shape
                                      :type {:headers domain}}
                                     {:text-map text-map})
            slot (some #(when (= field (:id %)) %) rows)]
        (is (= text-map (:type-fn-id slot)))
        (is (= token (history/token slot)))
        (is (= domain (history/logical-body (history/resolve-token (history/token slot)))))))))


(deftest action-result-admits-partial-maps-under-its-historical-field
  (let [field (ids/slot-id (ids/fn-id "web.crud" :html-action-response) :result)
        source (ids/slot-id (ids/fn-id "web.crud" :_action-status) :result)
        partial-result (ids/fn-id "web.crud" :_partial-response-shape)
        domain [:union :null [:map :any :any]]
        physical (ids/primitive-fn-id :any)
        resolve-type {:_partial-response-shape partial-result domain physical}
        slot (history/immutable-slot {:kind :slot :id field :type-fn-id physical
                                      :source-slot-id source :required false} resolve-type)
        stored-contract (history/resolve-token (history/token slot))]
    (is (= partial-result (:type-fn-id slot)))
    (is (true? (:required slot)))
    (is (false? (:after-required stored-contract)))
    (is (= domain (history/logical-body stored-contract)))))


(defn- force-value
  [value]
  (cond (map? value) (into {} (map (fn [[key item]] [key (force-value item)])) value)
        (sequential? value) (mapv force-value value)
        :else value))


(defn- observe
  "Record children stay lazy. Demand the finite fixture data inside the catch."
  [compiled args]
  (try {:value (force-value ((:invoke compiled) args {}))}
       (catch clojure.lang.ExceptionInfo error {:type (:type (ex-data error)) :code (:code (ex-data error))})))


(def box {:name :box :type {:items [:list :text]}})


(deftest a-record-constructor-keeps-its-identity-and-its-exact-field-domain
  (let [{:keys [source stored records cold prepared frozen owner]} (fixture/fixture [box] :box)
        field (ids/slot-id owner :items)
        originals (parse/parse-prepared-module prepared)
        emitted (into {} (map (juxt (juxt :kind :id) identity)) records)
        type-id (get-in cold [:fields field :type-fn-id])
        expected (:constraint (get-in cold [:fns owner]))]
    (is (= {} (:aliases cold)))
    (is (= (ids/primitive-fn-id :sequence) type-id))
    (is (receipt/receipt? expected))
    (doseq [row originals :when (contains? #{:fn :slot :fn-slot} (:kind row))]
      (is (= row (cond-> (get emitted [(:kind row) (:id row)])
                   (= owner (:id row)) (assoc :constraint (:constraint row))))))
    (is (= (get-in frozen [:fns owner :constraint]) expected))
    (is (= {:items [:list :text]} (:type (descriptor/resolve-descriptor cold owner))))
    (is (= {:items [:list :text]}
           (records/stored-type-ref owner {:fn-by-id (:fns cold) :slot-by-id (:fields cold) :slots-by-fn (:members cold)})))
    (is (= (get-in source [:analysis :scopes [] :signature]) (get-in stored [:analysis :scopes [] :signature])))
    (doseq [args [{:items ["x" "y"]} {:items ["x" false]} {:items false} {:items nil} {}]]
      (is (= (observe source args) (observe stored args))))
    (is (= {:value {:items ["x"]}} (observe stored {:items ["x"]})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:items ["x" false]}))))))


(deftest a-shared-record-type-uses-the-same-physical-row-in-all-consumers
  (let [{:keys [source stored cold]}
        (fixture/fixture [box {:name :envelope :type {:left :box :right :box}}] :envelope)
        owner (ids/fn-id "empty-record-fixture" :box)
        field (ids/slot-id owner :items)
        schema (get-in cold [:fields field :type-fn-id])]
    (is (= (ids/primitive-fn-id :sequence) schema))
    (is (receipt/receipt? (get-in cold [:fns owner :constraint])))
    (is (= {:value {:left {:items ["a"]} :right {:items ["b"]}}}
           (observe source {:left {:items ["a"]} :right {:items ["b"]}})
           (observe stored {:left {:items ["a"]} :right {:items ["b"]}})))
    (is (= :execution-error/type-mismatch
           (:type (observe stored {:left {:items ["a" false]} :right {:items []}}))))))


(deftest native-record-references-retain-their-original-physical-abi
  (let [{:keys [source stored records prepared]}
        (fixture/fixture [box {:name :echo :args {:payload :box} :return-type :box}]
                         :echo {:echo (fn [args _] (runtime/resolve-arg args :payload))})
        native (ids/fn-id "empty-record-fixture" :echo)
        payload (ids/slot-id native :payload)
        before (filter #(or (= native (:id %)) (= payload (:id %))
                            (and (= :fn-slot (:kind %)) (= native (:fn-id %))))
                       (parse/parse-prepared-module prepared))
        emitted (into {} (map (juxt (juxt :kind :id) identity)) records)]
    (doseq [row before]
      (is (= row (cond-> (get emitted [(:kind row) (:id row)])
                   (= :fn (:kind row)) (dissoc :input-type-fn-id)))))
    (is (= {:value {:items ["x"]}} (observe source {:payload {:items ["x"]}})
           (observe stored {:payload {:items ["x"]}})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:payload {:items ["x" false]}}))))))


(defn- failure-code
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))


(deftest the-original-prepared-record-controls-emission-and-named-proof
  (let [originals [(assoc box :namespace "fixture")]
        prepared (parse/prepare-module originals {} {})
        original (first (:fn-defs prepared))
        owner (ids/fn-id "fixture" :box)
        field (ids/slot-id owner :items)
        raw (parse/parse-prepared-module prepared)
        changed (mapv #(if (= field (:id %)) (assoc % :type-fn-id (ids/primitive-fn-id :any)) %) raw)
        environment (source-context/environment prepared)
        checked (source/verify-module (source/plan-module originals prepared) prepared)
        entry (first (:definitions checked))
        altered (update-in entry [:v2 :declaration-records]
                           #(mapv (fn [row] (if (= owner (:id row)) (assoc-in row [:constraint 1 0 4] [:list :any]) row)) %))
        package (snapshot/package-index prepared originals)]
    (is (= :precise-record-origin-required
           (failure-code #(source-context/declaration-context environment original changed []))))
    (is (= {:items [:list :text]} (:body ((named/lookup package (constantly entry)) :box))))
    (is (= :named-record-evidence-required (failure-code #((named/lookup package (constantly altered)) :box))))))


(deftest nullable-and-false-elements-stay-precise-in-shared-record-fields
  (let [{:keys [source stored]}
        (fixture/fixture [{:name :box :type {:items [:list [:union :null :bool :text]]}}] :box)]
    (doseq [value [[nil false "x"] [] ["x" 1] nil false]]
      (is (= (observe source {:items value}) (observe stored {:items value}))))
    (is (= {:value {:items [nil false "x"]}} (observe stored {:items [nil false "x"]})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:items ["x" 1]}))))))


(deftest a-derived-record-constructor-keeps-its-precise-inherited-field
  (let [{:keys [source stored]}
        (fixture/fixture [box {:name :derived :parent :box}] :derived)]
    (is (= {:value {:items ["x" "y"]}}
           (observe source {:items ["x" "y"]}) (observe stored {:items ["x" "y"]})))
    (is (= :execution-error/type-mismatch (:type (observe stored {:items ["x" false]}))))))


(deftest a-record-field-keeps-its-authored-text-enum-through-storage
  (let [domain [:refine :text {:constraint [:in #{"on" "off"}]}]
        {:keys [source stored owner cold]} (fixture/fixture [{:name :choice :type {:label domain}}] :choice)
        field (ids/slot-id owner :label)]
    (is (= (ids/primitive-fn-id :text) (get-in cold [:fields field :type-fn-id])))
    (is (= domain (:type (first (receipt/entries (get-in cold [:fns owner :constraint]))))))
    (doseq [program [source stored]]
      (is (= {:value {:label "off"}} (observe program {:label "off"})))
      (is (= :execution-error/type-mismatch (:type (observe program {:label "other"})))))
    (doseq [bad [[:refine :text {:constraint [:in #{"on"}] :unknown true}]
                 [:refine :text {:constraint [:in ["on" false]]}]
                 [:refine :text {:constraint [:in "on"]}]]]
      (is (false? (boolean (format/collection-type? keyword? bad)))))))


(deftest a-record-field-proves-an-ambiguous-nominal-leaf-in-its-declaring-namespace
  (let [originals [{:namespace "alpha" :name :item :type {:label :text}}
                   {:namespace "beta" :name :item :type {:label :int}}
                   {:namespace "alpha" :name :box :type {:rows [:list :item]}}]
        prepared (parse/prepare-module originals {} {})
        result (source/verify-module (source/plan-module originals prepared) prepared)
        entries (into {} (map (juxt :identity identity)) (:definitions result))
        package (snapshot/package-index prepared originals)
        owner (ids/fn-id "alpha" :box)
        other (assoc-in entries [owner :v2 :source :type :rows] [:list :beta/item])]
    (is (= {:rows [:list :alpha/item]} (:body ((named/lookup package entries) :alpha/box))))
    (is (= :named-record-evidence-required (failure-code #((named/lookup package other) :alpha/box))))))
