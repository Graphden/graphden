(ns graphden.input.rotation-history-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.ir :as ir]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(defn- signature
  [module name args returned effects]
  (let [id (ids/fn-id module name)]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace module :name name :args args :return returned :effects effects}
     :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]])) (keys args))}))


(deftest audit-events-keep-their-row-contract-across-the-sequence-alias
  (let [rows [:list {:actor-id :text :actor-label :text :status :text :vault-version [:union :int :null]
                     :failure-type [:union :null :text] :occurred-at :timestamptz}]
        reader (assoc-in (signature "sample" :events
                                    {:target-kind :text :target-id [:union :null :uuid]} rows #{:db})
                         [:root-entry :materialized-result?] true)
        consumer (assoc-in (signature "core.collections" :reverse '{:coll [:list a]} '[:list a] #{})
                           [:root-entry :collection-op] :reverse-items)
        target (:base-fn-id reader)
        route (random-uuid)
        parent [route [(random-uuid)]]
        writer (random-uuid)
        source [parent [(random-uuid)]]
        producer [route (conj (second parent) writer)]
        scope [route (conj (second parent) (random-uuid))]
        address [scope [(random-uuid)]]
        bindings {source {:binding-id writer :expression {:kind :ref :fn-id target}
                          :reference {:mode :value :actual-type rows} :expected-type :sequence}
                  address {:expression {:kind :projection :scope parent :path (second source)}
                           :reference {:mode :projection :source source :actual-type [:list :any]}
                           :expected-type rows}}
        analysis {:scopes {(second parent) {:bindings (select-keys bindings [source])}
                           (second producer) {:fn-id target :signature-source reader :signature {:return rows}}
                           (second scope) {:signature-source consumer :bindings (select-keys bindings [address])}}}
        cells {source {:op :invoke :type :sequence :scope producer :target-id target :binding-id writer}
               address {:op :read :type rows :source source}}
        scopes {scope consumer producer reader}
        proof #(#'ir/projected-materialized-rows %1 %2 %3 address rows)
        checked (proof analysis cells scopes)
        event {:actor-id "actor" :actor-label "Reader" :status "ok" :vault-version 1
               :failure-type nil :occurred-at (java.time.Instant/ofEpochSecond 3)}]
    (is (= rows checked))
    (when checked
      (let [validate (validator/build checked)
            events [event (assoc event :vault-version nil :failure-type "unavailable")]]
        (is (identical? events (validate events)))
        (is (thrown? clojure.lang.ExceptionInfo (validate [event (dissoc event :status)])))
        (is (thrown? clojure.lang.ExceptionInfo (validate [event (assoc event :vault-version "1")])))))
    (is (nil? (proof analysis (assoc-in cells [source :binding-id] (random-uuid)) scopes)))
    (is (nil? (proof analysis (assoc-in cells [address :nil-when-absent?] true) scopes)))
    (is (nil? (proof analysis cells (assoc-in scopes [producer :root-entry :effects] #{}))))
    (is (nil? (proof analysis cells (assoc-in scopes [scope :base-fn-id] (random-uuid)))))
    (is (nil? (proof (assoc-in analysis [:scopes (second producer) :signature :return] [:list :any]) cells scopes)))
    (is (nil? (proof (assoc-in analysis [:scopes (second scope) :bindings address :reference :source] address)
                     cells scopes)))))
