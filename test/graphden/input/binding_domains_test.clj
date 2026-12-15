(ns graphden.input.binding-domains-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.ir :as ir]
    [graphden.input.mapped-sequence :as mapped]
    [graphden.input.metadata :as metadata]
    [graphden.input.module :as module]
    [graphden.input.source-context :as source-context]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.schema.graph.schema :as schema]
    [graphden.storage.postgres.codec :as codec]
    [graphden.test-infra.input-rows :as stored-rows]
    [graphden.types.field-receipt :as receipt]
    [graphden.types.nominal :as nominal]
    [graphden.types.validator :as validator]))


(def ^:private owner (ids/fn-id "record-policy" :child))
(def ^:private parent (ids/fn-id "record-policy" :native))
(def ^:private input (ids/fn-id "record-policy" :input-type))
(def ^:private slot (ids/slot-id parent :items))
(def ^:private provided (ids/slot-id parent :provided))
(def ^:private physical (ids/primitive-fn-id :sequence))
(def ^:private binding-id (ids/binding-id owner slot))


(defn- slot-row
  [id name]
  {:kind :slot :id id :name (clojure.core/name name) :type-fn-id physical})


(defn- member
  [id position]
  {:kind :fn-slot :id (ids/fn-slot-id input id) :fn-id input :slot-id id :position position})


(defn- parse-records
  [type]
  (let [declarations [{:kind :fn :id owner :parent-ids [parent] :input-type-fn-id input}
                      {:kind :fn :id input} (slot-row slot :items) (slot-row provided :provided)
                      (member slot 0) (member provided 1)]
        names {:native parent :child owner}
        contract {:type {:items :sequence :provided :sequence}
                  :fields [{:id slot :name :items :type :sequence} {:id provided :name :provided :type :sequence}]}
        options {:context-for (constantly {:fn-id owner :origin-ledger {} :scope [owner []] :input-type-id input
                                           :contract contract :name->id names
                                           :binding-id (fn [_ [field]] (ids/binding-id owner field))
                                           :declaration-records declarations
                                           :resolve-config-type (partial #'source-context/checked-config-type names "record-policy" declarations)})}
        source {:input-format 2 :namespace "record-policy"
                :fns [{:name :child :parent :native :bind {:items [:project [:provided]]}
                       :configure {[:items] {:type type}}}]}
        parsed (module/parse-module-v2 source options)
        emitted (module/emit-module-v2 parsed options)]
    (is (= source emitted))
    (is (= (:records parsed) (:records (module/parse-module-v2 emitted options))))
    (conj (:records parsed) {:kind :fn :id parent})))


(defn- active-type
  [ctx declared]
  (let [row (get-in ctx [:bindings binding-id])
        configured (metadata/apply-overlays ctx declared [row] {:scope [owner []] :declaration-order [owner]})]
    (:type (descriptor/find-node (:contract configured) [slot]))))


(defn- code
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(deftest closed-binding-domains-survive-physical-record-reload
  (let [text (parse-records [:list :text])
        numbers (parse-records [:list :int])
        drop-domain #(remove (fn [row] (= input (:id row))) %)]
    (is (= (drop-domain text) (drop-domain numbers)))
    (is (not= text numbers))
    (doseq [[records type good bad] [[text [:list :text] ["tag"] [42]] [numbers [:list :int] [42] ["tag"]]]]
      (let [physical-rows (mapv (fn [r]
                                  (if (contains? r :constraint)
                                    (let [field (select-keys r [:constraint])
                                          stored (codec/encode-row field schema/fn-fields)]
                                      (merge r (codec/decode-row stored schema/fn-fields)))
                                    r)) records)
            cold (stored-rows/collect physical-rows owner (constantly nil))
            declared (descriptor/resolve-contract cold owner)
            effective (active-type cold declared)
            reject-other (descriptor/update-node declared [slot] #(assoc % :type (if (= :int (second type)) [:list :text] [:list :int])))]
        (is (= records physical-rows))
        (is (contains? (:bindings (stored-rows/collect records input (constantly nil))) binding-id))
        (is (= {} (:source-binding-types cold)))
        (is (= physical (get-in cold [:bindings binding-id :type-override-fn-id])))
        (is (= type effective))
        (is (= [] (validator/validate! effective [])))
        (is (= good (validator/validate! effective good)))
        (is (thrown? clojure.lang.ExceptionInfo (validator/validate! effective bad)))
        (is (= :type-widening (code #(active-type cold reject-other))))))))


(deftest binding-domain-must-match-the-exact-physical-declaration
  (let [records (parse-records [:list :text])
        corrupt (fn [at value]
                  (mapv #(if (= input (:id %)) (assoc-in % (into [:constraint 2 0] at) value) %) records))
        collect #(stored-rows/collect % owner (constantly nil))]
    (is (= receipt/binding-tag (first (:constraint (some #(when (= input (:id %)) %) records)))))
    (doseq [[offset value] [[0 (str parent)] [1 (str (ids/binding-id owner provided))]
                            [2 [(str binding-id)]] [3 [(str provided)]] [4 (str (ids/primitive-fn-id :any))]
                            [5 [:list :int]] [6 "wrong"]]]
      (is (= :binding-type-receipt-mismatch (code #(collect (corrupt [offset] value))))))
    (doseq [[key value] [[:fn-id parent] [:target-path [provided]] [:scope-path [binding-id]]
                         [:type-override-fn-id (ids/primitive-fn-id :any)]]]
      (is (= :binding-type-receipt-mismatch
             (code #(collect (mapv (fn [r] (if (= binding-id (:id r)) (assoc r key value) r)) records))))))))


(deftest declared-list-checks-retain-lazy-demand-and-require-the-original-writer
  (let [type [:list :text]
        field [slot]
        address [[owner []] field]
        reference {:mode :value :actual-type [:list :any]}
        binding {:binding-id binding-id :origin-fn-id owner :expected-type type :reference reference
                 :expression {:kind :ref :fn-id parent}}
        row {:id binding-id :fn-id owner :target-path field :expression-kind "ref" :ref-fn-id parent}
        contract {:type {:items type} :fields [{:id slot :name :items :type type}]}
        graph {::ir/input-bindings {binding-id row} :scopes {[] {:declared-contract contract :bindings {address binding}}
                                                             [binding-id] {:fn-id parent :signature {:return [:list :any]}
                                                                           :signature-source {:root-entry {:args {}}}}}}
        expressions {address {:op :invoke :type type :target-id parent :scope [owner [binding-id]] :binding-id binding-id}}
        check (fn [analysis expressions address expected]
                (#'ir/stored-list-read analysis expressions {} address expected))
        validate (mapped/build-check (check graph expressions address type))
        reads (atom [])
        result (validate (lazy-seq (swap! reads conj :head) (cons "ok" (lazy-seq (swap! reads conj :tail) [42]))))]
    (is (vector? (validate ["ok"])))
    (is (empty? @reads))
    (is (= "ok" (first result) (first result)))
    (is (= [:head] @reads))
    (is (thrown? clojure.lang.ExceptionInfo (second result)))
    (is (= [:head :tail] @reads))
    (is (nil? (check (assoc-in graph [::ir/input-bindings binding-id :ref-fn-id] owner) expressions address type)))
    (is (nil? (check (assoc-in graph [:scopes [binding-id] :signature :return] type) expressions address type)))
    (is (nil? (check (assoc-in graph [:scopes [binding-id] :signature-source :root-entry :args :func] '[:fn {:a a} b]) expressions address type)))
    (is (nil? (check (assoc-in graph [:scopes [] :declared-contract :fields 0 :type] '[:list a]) expressions address type)))))


(deftest binding-configurations-on-inherited-fields-preserve-the-empty-local-input-type
  (let [parent-input (random-uuid)
        wrapper (random-uuid)
        records (mapv (fn [row]
                        (cond (= :fn-slot (:kind row)) (assoc row :fn-id parent-input :id (ids/fn-slot-id parent-input (:slot-id row)))
                              (= parent (:id row)) (assoc row :input-type-fn-id parent-input)
                              :else row)) (parse-records [:list :text]))
        records (conj records {:kind :fn :id parent-input} {:kind :fn :id wrapper :constraint [:list [nominal/tag (str input)]]})
        cold (stored-rows/collect records wrapper (constantly nil))
        tables {:fn-by-id (:fns cold) :slot-by-id (:fields cold) :slots-by-fn (:members cold)}]
    (is (= {} (:type (descriptor/resolve-descriptor cold input)) (records/stored-type-ref input tables)))
    (is (= [:list {}] (:type (descriptor/resolve-descriptor cold wrapper)) (records/stored-type-ref wrapper tables)))))


(deftest bottom-keeps-its-physical-any-fk-and-its-empty-domain
  (let [records (parse-records :never)
        cold (stored-rows/collect records owner (constantly nil))]
    (is (= (ids/primitive-fn-id :any) (get-in cold [:bindings binding-id :type-override-fn-id])))
    (is (= :never (active-type cold (descriptor/resolve-contract cold owner))))
    (is (not= records (parse-records :any)))
    (doseq [datum [nil false [] "tag"]]
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! :never datum))))))
