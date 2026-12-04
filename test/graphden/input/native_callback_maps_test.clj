(ns graphden.input.native-callback-maps-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.native-callback-maps :as callbacks]
    [graphden.packages.implementation :as implementation]))


(defn- implementations
  []
  (implementation/evaluate
    (apply str
           (map pr-str
                '[(ns graphden.test.map-callback-shapes (:require [graphden.executor.defbase :refer [defbase]]))
                  (defmacro opaque
                    [x]
                    x)
                  (defbase fixed [cb] (cb {:a nil :b false}))
                  (defbase shadow [cb] (let [cb identity] (cb {:a nil :b false})))
                  (defbase escaped [cb] (vector cb (cb {:a nil :b false})))
                  (defbase quoted [cb] (quote (cb {:a nil :b false})))
                  (defbase macro-use [cb] (opaque (cb {:a nil :b false})))
                  (defbase unknown [cb m] (cb m))
                  (defbase inconsistent [cb] [(cb {:a nil :b false}) (cb {:b false})])
                  (def impls
                    {:fixed fixed :shadow shadow :escaped escaped :quoted quoted
                     :macro-use macro-use :unknown unknown :inconsistent inconsistent})]))
    false))


(deftest evidence-is-local-to-the-exact-trusted-implementation-and-declared-fields
  (let [shape [:fn {:a :any :b :any} :any]
        proof (fn [impl arg] (-> (callbacks/annotate-signature {} {:args {:cb arg} :impl impl}) meta ::callbacks/call-maps))
        old (:fixed (implementations))]
    (binding [callbacks/*implementation-calls* (java.util.IdentityHashMap.)]
      (let [{:keys [fixed] :as current} (implementations)]
        (is (= {:cb shape} (proof fixed shape)))
        (is (nil? (proof old shape)))
        (is (nil? (proof fixed [:fn {:a :any} :any])))
        (doseq [[name impl] (dissoc current :fixed)]
          (is (nil? (proof impl shape)) name))))
    (is (nil? (proof old shape)))))
