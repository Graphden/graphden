(ns graphden.input.list-builder-execution-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.executor.runtime :as runtime]
    [graphden.input.list-builder :as builder]
    [graphden.input.list-execution :as execution]
    [graphden.packages.records.ids :as ids]))


(deftest builder-ref-demand-and-call-cache-match-sequence-compilation
  (let [owner (ids/fn-id "fixture" :host)
        source (ids/fn-id "fixture" :source)
        bomb (ids/fn-id "fixture" :bomb)
        binding-id (ids/binding-id owner (ids/slot-id owner :items))
        names {:source source :bomb bomb}
        form [:list-builder {:items [[:ref :source {:type :int}] [:ref :source] [:ref :bomb]] :tail :open}]
        fragment (assoc (builder/parse-fragment binding-id form names) :owner-id owner :target-id (ids/slot-id owner :items))
        trace (assoc (builder/link-fragments [fragment]) :fragments [fragment])
        env (lookups/build-lookups {:fns (mapv (fn [[n id]] {:id id :name (name n) :parent-ids []}) names)})]
    (doseq [delays? [false true]]
      (let [calls (atom [])
            callables {source (fn [_ _] (swap! calls conj :source) 42)
                       bomb (fn [_ _] (throw (ex-info "Unselected branch" {})))}
            run (execution/compile-construction trace {:lazy-seq? delays? :child-callables callables :lookups env})
            cells (run {} {:graphden.executor.compile-eager/call-cache (java.util.HashMap.)})]
        (is (empty? @calls))
        (let [values (take 2 cells)]
          (if delays?
            (do
              (is (every? delay? values))
              (is (empty? @calls))
              (is (= [42 42] (mapv deref values))))
            (is (= [42 42] (vec values)))))
        (is (= [:source] @calls))))))


(deftest typed-list-ref-checks-only-when-its-value-is-demanded
  (let [owner (ids/fn-id "fixture" :host)
        target (ids/slot-id owner :items)
        source (ids/fn-id "fixture" :source)
        fragment (merge (builder/origin owner target)
                        (builder/parse-fragment (ids/binding-id owner target)
                                                [:list-builder {:items [[:value 1] [:ref :source {:type :int}]] :tail :open}]
                                                {:source source}))
        trace (assoc (builder/link-fragments [fragment]) :fragments [fragment])]
    (doseq [delayed? [true false]]
      (let [calls (atom 0)
            options {:lazy-seq? delayed? :lookups (lookups/build-lookups {})
                     :child-callables {source (fn [_ _] (swap! calls inc) 1.5)}}
            values ((execution/compile-construction trace options) {} {})
            read-value (if delayed? deref identity)]
        (is (= 1 (read-value (first values))))
        (is (zero? @calls))
        (is (thrown? clojure.lang.ExceptionInfo (read-value (second values))))
        (is (= 1 @calls))))))


(deftest frame-list-arguments-do-not-pull-more-than-the-consumer-requests
  (let [names (mapv #(keyword (str "item-" %)) (range 35))
        calls (atom [])
        arguments (into {:tail (runtime/thunk #(do (swap! calls conj :tail) [35]))}
                        (map-indexed (fn [i name]
                                       [name (runtime/thunk #(do (swap! calls conj i) i))]))
                        names)
        values ((execution/compile-arguments names) arguments {})]
    (is (empty? @calls))
    (is (= [0 1] (vec (take 2 values))))
    (is (= [0 1] @calls))
    (is (= (vec (range 36)) (vec values)))
    (is (= (conj (vec (range 35)) :tail) @calls))))


(deftest continuation-is-addressed-and-inherited-in-order
  (let [target (ids/slot-id (ids/fn-id "fixture" :base) :items)
        fragment (fn [name value tail]
                   (let [owner (ids/fn-id "fixture" name)
                         form [:list-builder {:tail tail :items [[:value value]]}]]
                     (assoc (builder/parse-fragment (ids/binding-id owner target) form {})
                            :owner-id owner :target-id target)))
        head (fragment :head 1 :open)
        next-step (fragment :middle 2 :open)
        chain (fn [fragments] (assoc (builder/link-fragments fragments) :fragments fragments))
        trace (chain [head next-step])
        address (:open-continuation trace)
        opts {:lookups (lookups/build-lookups {}) :child-callables {} :lazy-seq? false}
        run (fn [trace opts] ((execution/compile-construction trace opts) {} {}))]
    (is (= [1 2] (run trace opts)))
    (is (= [1 2] (run trace (assoc opts :continuations {address [:value nil]}))))
    (is (= [1 2 nil false] (run trace (assoc opts :continuations {address [:value [nil false]]}))))
    (is (= [1 2 3] (mapv deref (run trace (assoc opts :lazy-seq? true :continuations {address [:value [3]]})))))
    (is (thrown? clojure.lang.ExceptionInfo
          (run (chain [head (fragment :middle 2 :closed)]) (assoc opts :continuations {address [:value [3]]}))))
    (is (thrown? clojure.lang.ExceptionInfo (run trace (assoc opts :continuations {address [:ref :unknown]}))))))
