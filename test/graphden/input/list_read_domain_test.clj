(ns graphden.input.list-read-domain-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]
    [graphden.types.validator :as validator]))


(defn- hof-source
  [name fields]
  (let [id (ids/fn-id "core.hof" name)]
    {:base-fn-id id
     :root-entry {:fn-id id :namespace "core.hof" :name name :args fields :return '[:list a] :effects #{}}
     :argument-paths (into {} (map (fn [k] [k [(ids/slot-id id k)]]) (keys fields)))}))


(deftest projected-filter-result-validates-rows-at-sort
  (let [sort-source (hof-source :sort-by '{:coll [:union :null [:list a]] :key-fn [:fn {:item a} b #{} :unknown]})
        filter-source (hof-source :filter '{:coll [:union :null [:list a]] :pred [:fn {:item a} :bool #{} :unknown]})
        root (random-uuid)
        scope [root [(random-uuid)]]
        address [scope (get-in sort-source [:argument-paths :coll])]
        source [scope [(random-uuid)]]
        writer (random-uuid)
        child [root (conj (second scope) writer)]
        target (random-uuid)
        rows-type [:list [:list :any]]
        expected [:union :null rows-type]
        expressions {address {:op :read :type expected :source source}
                     source {:op :invoke :type :sequence :scope child :target-id target :binding-id writer}}
        bindings {address {:binding-id (random-uuid) :expected-type expected
                           :expression {:kind :projection :scope scope :path (second source)}
                           :reference {:mode :projection :source source :actual-type [:list :any]}}
                  source {:binding-id writer :expected-type :sequence :expression {:kind :ref :fn-id target}
                          :reference {:mode :value :actual-type rows-type}}}
        analysis {:scopes {(second scope) {:signature-source sort-source :bindings bindings}
                           (second child) {:fn-id target :signature-source filter-source :signature {:return rows-type}}}}
        scopes {scope sort-source child filter-source}
        prove #(domain/projected-filter-sort-read-type analysis %1 %2 address expected)
        checked (prove expressions scopes)]
    (is (= expected checked))
    (when checked
      (let [inner (lazy-seq (throw (ex-info "Unexpected inner realization" {})))
            rows [inner]
            validate (validator/build checked)]
        (is (identical? rows (validate rows)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"required type" (validate ["scalar"])))))
    (is (nil? (domain/projected-filter-sort-read-type
                (assoc-in analysis [:scopes (second child) :signature :return] [:list :any])
                expressions scopes address expected)))
    (is (= expected (domain/projected-filter-sort-read-type
                      (-> analysis
                          (assoc-in [:scopes (second child) :signature :return] [:list :any])
                          (assoc-in [:scopes (second scope) :bindings source :reference :actual-type] [:list :any]))
                      expressions scopes address expected)))
    (is (nil? (prove (assoc-in expressions [address :presence-source] source) scopes)))
    (is (nil? (prove (assoc-in expressions [source :binding-id] (random-uuid)) scopes)))
    (is (nil? (prove expressions (assoc-in scopes [scope :argument-paths :coll] [(random-uuid)]))))
    (is (nil? (prove expressions (assoc-in scopes [child :root-entry :effects] #{:io}))))))
