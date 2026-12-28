(ns graphden.editor.template-source-test
  (:require
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]]
    [graphden.editor.template-source :as templates]
    [graphden.executor.browser-source :as source]))


(deftest installed-template-reads-only-the-linked-declaration
  (let [path "resources/packages/app/ui-config/fns.edn"
        module {:namespace "app.ui-config" :input-format 2
                :fns [{:name :public}] :private-fns [{:name :helper}]}
        read-module (fn [modules]
                      (binding [source/*installed-inputs* {:template-modules modules}]
                        (templates/module "app/ui-config")))]
    (with-redefs [io/resource (fn [& _] (throw (AssertionError. "Unexpected classpath access")))]
      (is (identical? module (read-module {path module})))
      (doseq [invalid [nil {} {path (dissoc module :input-format)}
                       {path (assoc module :namespace "app.other")}
                       {path (assoc-in module [:fns 0 :args] {})}
                       {path (assoc-in module [:private-fns 0 :args] {})}
                       {path (assoc module :fns nil)}]]
        (is (thrown? clojure.lang.ExceptionInfo (read-module invalid)))))))
