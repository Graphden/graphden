(ns graphden.input.scoped-program-memo-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.hof-memo :as hof]
    [graphden.input.scoped-program-memo :as scoped]))


(deftest version-panel-relays-preserve-the-supplied-domain
  (let [source [[:handler [:first]] [:request]]
        root [:handler [:next]]
        at [root [:request]]
        fields [{:address source :type :text}]
        plan {:expressions {at {:op :read :source source :type :text}}
              :value-obligations {at [:text]}}
        compare-inputs #(#'hof/panel-inputs % root fields)]
    (is (= {:op :supplied :type :text} (get-in (compare-inputs plan) [:expressions at])))
    (doseq [changed [(assoc-in plan [:expressions at :default] nil)
                     (assoc-in plan [:expressions at :source] [root [:other]])
                     (assoc-in plan [:value-obligations at] [:text :uuid])]]
      (is (nil? (compare-inputs changed))))))


(deftest supplied-map-binders-respect-repeated-type-variables
  (let [code (fn [x y]
               (#'scoped/supplied-value-binders
                {:a {:op :supplied :type [:union :null [:map x :any]]}
                 :b {:op :supplied :type [:map y :text]}}))]
    (is (= (code 'a 'a) (code 'b 'b)))
    (is (not= (code 'a 'a) (code 'a 'b)))))
