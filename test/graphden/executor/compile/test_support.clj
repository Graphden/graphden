(ns graphden.executor.compile.test-support
  "Compile stored input declarations and exercise their named executor entry."
  (:require
    [graphden.executor.compile-runtime :as executor]
    [graphden.executor.defbase :refer [defbase]]
    [graphden.input.analysis :as analysis]
    [graphden.input.compile :as compile]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.types.check :as check]))


(defbase pair [left right]
  [left right])


(defbase echo [value]
  value)


(defn binding-row
  "Attach metadata or a projection to one physical reader occurrence."
  [[[owner scope] path :as address] attributes]
  (merge {:id (fixture/id [:binding address]) :fn-id owner :scope-path scope
          :target-path path :value-present false}
         attributes))


(defn prepare
  [definitions functions & rows]
  (let [{:keys [analysis context]} (fixture/model definitions :root)
        root (fixture/id :root)
        context (update context :bindings into (map (juxt :id identity) rows))
        graph (if (seq rows)
                (analysis/analyze-effective-input context root {:check-expression check/check-input-binding})
                analysis)
        closure (compile/compile-named graph {:context context
                                              :implementations (fixture/implementations definitions functions)})]
    {::executor/named-root [root closure]}))


(defn rejection-code
  [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))
