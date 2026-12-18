(ns ^:serial graphden.crud.structured-presentation-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.fn-execution.lookup :as lookup]
    [graphden.crud.value-form :as forms]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]))


(deftest installed-presentation-checks-the-caller-and-retains-jvm-values
  (let [root (random-uuid)
        child (random-uuid)
        denied (atom nil)
        effects (atom #{})
        calls (atom [])
        ctx {:storage :caller :stock-application-source :installed
             :execute-guard (fn [_ id]
                              (when (= id @denied)
                                (throw (ex-info "Denied" {}))))}
        render #(forms/execute-presentation ctx "render" {:value :example})]
    (with-redefs [source/with-snapshot (fn [storage f]
                                         (is (= :caller storage))
                                         (f :snapshot :policy))
                  lookup/query-fn-by-name (fn [storage n]
                                            (is (= [:snapshot "render"] [storage n]))
                                            {:id root})
                  view/collect (fn [storage id policy]
                                 (is (= [:snapshot root :policy] [storage id policy]))
                                 :frozen)
                  compile/compile-boot-stored
                  (fn [_ frozen id]
                    (is (= [:frozen root] [frozen id]))
                    {:analysis {:dependencies [{:target-fn-id child}]
                                :scopes {[] {:signature {:effects #{}}}
                                         [child] {:signature {:effects @effects}}}}
                     :invoke (runtime/named-input-closure
                               (fn [args context]
                                 (swap! calls conj (:allowed-effects context))
                                 [:span (:value args)]) [:value])})]
      (is (= [:span :example] (render)))
      (doseq [id [root child]]
        (reset! denied id)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Denied" (render))))
      (reset! denied nil)
      (reset! effects #{:db})
      (is (thrown? clojure.lang.ExceptionInfo (render)))
      (is (= [#{}] @calls)))))
