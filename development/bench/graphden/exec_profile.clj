(ns graphden.exec-profile
  "Measure a compiled, two-node callback over a range of integers.
   Run with clojure -M:dev:test:bench -m graphden.exec-profile."
  (:require
    [criterium.core :as crit]
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.executor.interface :as exec]
    [graphden.input.compile :as compile]
    [graphden.input.compiler-fixture :as fixture]))


(defbase map-range [callback n]
  (mapv callback (range n)))


(defbase scale [value]
  (* 3 value))


(defbase offset [item]
  (+ 7 item))


(defn workload
  "Prepare the checked graph outside the timed section."
  []
  (let [definitions {:root {:input {:callback [:fn {:item :int} :int #{}] :n :int}
                            :return [:list :int]
                            :bindings {[:callback] {:ref :scale}}}
                     :scale {:input {:value :int} :return :int :lambda-params [:item]
                             :bindings {[:value] {:ref :offset}}}
                     :offset {:input {:item :int} :return :int}}
        {:keys [analysis context]} (fixture/model definitions :root)
        implementations (fixture/implementations definitions {:root map-range :scale scale :offset offset})
        closure (compile/compile-named analysis {:context context :implementations implementations})
        root (fixture/id :root)
        ctx {::executor/named-root [root closure]}]
    (fn [n] (exec/execute ctx root {:n n}))))


(defn -main
  [& _]
  (let [run (workload)]
    (when-not (= [21 24 27 30 33] (run 5))
      (throw (ex-info "Unexpected callback result" {})))
    (dotimes [_ 30] (run 500))
    (crit/quick-bench (run 2000))))
