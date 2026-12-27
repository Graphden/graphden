(ns graphden.packages.inputfixture.native.impls)


(def impls
  (let [arithmetic @(requiring-resolve 'graphden.packages.core.arithmetic.impls/impls)]
    {:reference-floor (:floor arithmetic) :reference-power (:pow arithmetic)}))
