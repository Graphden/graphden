(ns ^:serial graphden.crud.structured-presentation-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.crud.fn-execution.lookup :as lookup]
    [graphden.crud.structured-run :as run]
    [graphden.crud.value-form :as forms]
    [graphden.crud.value-repr :as repr]
    [graphden.executor.browser-source :as source]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.input.compile :as compile]
    [graphden.input.read-view :as view]
    [graphden.input.stock-source :as stock]
    [graphden.tenancy.context :as tenancy]))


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


(deftest only-anonymous-platform-templates-use-installed-source
  (let [ctx {:storage :caller :stock-source :installed}
        render #(run/execute-server-presentation ctx "render" {})]
    (with-redefs [stock/with-snapshot (fn [current _]
                                        (is (nil? tenancy/*current-principal*))
                                        (is (= ctx current))
                                        (throw (ex-info "Installed" {})))
                  source/with-snapshot (fn [storage _] (is (= :caller storage)) (throw (ex-info "Caller" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed" (render)))
      (binding [tenancy/*current-principal* {:authenticated? false}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Installed" (render)))
        (is (= {:authenticated? false} tenancy/*current-principal*))
        (tenancy/with-org "personal"
                          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Caller" (render)))))
      (binding [tenancy/*current-principal* {:user-id "reader"}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Caller" (render))))
      (tenancy/with-org "personal"
                        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Caller" (render)))))))


(deftest open-callable-authorizes-the-closure-without-a-json-validator
  (let [[root target program] (repeatedly 3 random-uuid)
        field {:kind :input-field :address [[root []] [(random-uuid)]]
               :type [:fn {:arg :text} :text #{} :unknown]}
        analysis {:status :checked :dependencies [{:target-fn-id target}]
                  :public-input {:root {:fields [{:fields [field]}]}}}
        visited (atom #{})
        ctx {:execute-guard (fn [_ id] (swap! visited conj id))}]
    (with-redefs [compile/prepare-boot-stored (fn [_ _ _] {:analysis analysis :subprogram-targets #{program}})
                  compile/compile-prepared (fn [_]
                                             (throw (ex-info "Callable needs a reference first"
                                                             {:type :input/compile-rejected
                                                              :address (:address field)
                                                              :code :supplied-callable-validation-required})))]
      (is (= {:analysis (assoc analysis ::run/open-callback? true) :runnable nil}
             (run/editor-input ctx {} root)))
      (with-redefs [compile/compile-prepared (fn [_]
                                               (throw (ex-info "No public address"
                                                               {:type :input/compile-rejected
                                                                :code :supplied-callable-validation-required})))]
        (is (nil? (run/editor-input ctx {} root))))
      (is (= #{root target program} @visited))
      (with-redefs [compile/compile-prepared identity]
        (is (true? (get-in (run/editor-input ctx {} root) [:analysis :compiled-input?]))))
      (with-redefs [compile/compile-prepared (fn [_]
                                               (throw (ex-info "Other error"
                                                               {:type :input/compile-rejected :code :other})))]
        (is (nil? (run/editor-input ctx {} root)))))))


(deftest visible-literal-previews-share-the-renderer-and-omit-unverified-values
  (let [t [:refine :text [:matches "^test.*"]]
        field {:type t :edit-value "test1"}
        other (assoc field :edit-value "test2")
        invalid (assoc field :edit-value "invalid")
        hidden {:type t}
        nullable (assoc field :type [:union :null t])
        view {:occupied [field nullable other invalid hidden (assoc nullable :edit-value nil)]}
        calls (atom [])]
    (with-redefs [forms/registry-pairs (fn [_ _] [[t "preview"]])
                  run/execute-presentations (fn [_ target args]
                                              (swap! calls conj [target (count args)])
                                              (if (= target "preview")
                                                (mapv #(vector :span (:value %)) args)
                                                ["preview"]))]
      (let [result (repr/with-input-previews {} view)]
        (is (= [1 2] (mapv second @calls)))
        (is (= [["span" {} "test1"] ["span" {} "test1"] ["span" {} "test2"] nil nil nil]
               (mapv :literal-repr (:occupied result))))))
    (with-redefs [forms/registry-pairs (fn [_ _] (throw (ex-info "Unavailable" {})))]
      (is (= view (repr/with-input-previews {} view))))))
