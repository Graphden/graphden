(ns graphden.packages.listfixture.native.impls)


(def impls
  {:reference-difference (:sub @(requiring-resolve 'graphden.packages.core.arithmetic.impls/impls))})
