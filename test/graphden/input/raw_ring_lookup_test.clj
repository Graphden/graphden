(ns graphden.input.raw-ring-lookup-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.raw-ring-lookup :as ring]))


(deftest captured-fields-match-by-identity-and-lexical-scope
  (let [[owner outer inner field consumer computed] (repeatedly 6 random-uuid)
        callback [owner [outer]]
        scope [owner [outer inner]]
        lookup [owner [outer inner consumer]]
        source [callback [field]]
        target [scope [consumer]]
        local [scope [computed]]
        preferred [lookup [:preferred]]
        secondary [lookup [:secondary]]
        fallback [lookup [:fallback]]
        expressions {source {:op :supplied}
                     target {:op :invoke :scope lookup}
                     preferred {:op :literal :value field}
                     secondary {:op :literal :value nil}
                     fallback {:op :read :source local}}
        scopes {lookup {:argument-paths {:preferred [:preferred] :secondary [:secondary] :fallback [:fallback]}}}
        closure {:scope callback :external-addresses #{source} :raw-envelope-parameters [:input]}
        check #(ring/captured-fallbacks %1 scopes {:callback %2} #{target})]
    (is (= {lookup source} (check expressions closure)))
    (doseq [changed [(assoc-in expressions [preferred :value] (random-uuid))
                     (assoc-in expressions [fallback :source] source)
                     (assoc-in expressions [source :op] :invoke)
                     (assoc-in expressions [secondary :value] :other)]]
      (is (empty? (check changed closure))))
    (doseq [changed [(assoc closure :scope [owner [inner]])
                     (dissoc closure :raw-envelope-parameters)
                     (assoc closure :external-addresses #{})]]
      (is (empty? (check expressions changed))))))
