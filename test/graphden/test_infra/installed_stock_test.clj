(ns graphden.test-infra.installed-stock-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.browser-source :as source]
    [graphden.input.stock-source :as stock]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.types.core :as types]))


(deftest release-selection-follows-the-exact-resolved-package-set
  (let [pin (apply str (repeat 64 "b"))
        release {:directory "/test/release" :sha256 pin :image-fingerprint pin :installation-digest pin}
        names ["core" "storage" "web"]]
    (is (= release (installed/select-release {names release} names)))
    (doseq [wrong [["core" "web"] ["core" "web" "storage"] []]]
      (is (thrown? clojure.lang.ExceptionInfo (installed/select-release {names release} wrong))))
    (doseq [key (keys release)]
      (is (thrown? clojure.lang.ExceptionInfo (installed/select-release {names (dissoc release key)} names))))
    (is (thrown? clojure.lang.ExceptionInfo
          (installed/select-release {names (assoc release :directory "local")} names)))))


(deftest clones-share-only-their-templates-factory-programs
  (let [catalog {:branch (random-uuid) :fn [{:id (random-uuid)}] :slot [] :fn-slot [] :input-binding []}
        template (fn [] {:stock-catalog catalog ::installed/factory-programs (atom {})})
        original (assoc (template) :template-modules {"menu" {:input-format 2}})
        a (Object.)
        b (Object.)
        bind-source (fn [storage bootstrap] (:stock-source (installed/bind-context {} storage bootstrap)))
        left (bind-source a original)
        right (bind-source b original)
        cache #(::stock/factories (meta %))]
    (is (identical? a (:storage left)))
    (is (identical? b (:storage right)))
    (is (identical? (:template-modules original) (:template-modules right)))
    (is (= {} (:native-list-fields left)))
    (is (identical? (::installed/factory-programs original) (cache left)))
    (is (identical? (cache left) (cache right)))
    (is (not (identical? (cache left) (cache (bind-source a (template))))))))


(deftest direct-ring-requests-preserve-explicit-fields-and-host-extensions
  (let [base {:request-method :get :uri "/api/ui/root/plan"}
        request (assoc base :headers {"host" "localhost"} :async-channel (Object.)
                       :query-string "x=1" :body "payload" :cookies {"session" {:value "local"}})]
    (is (= (assoc base :body nil :query-string nil :headers {} :async-channel nil)
           (installed/ring-request base)))
    (is (= request (installed/ring-request request)))))


(deftest direct-requests-use-the-callers-source-policy
  (let [storage (Object.)
        ctx {:storage storage :stock-source :installed}
        root (random-uuid)]
    (with-redefs [stock/with-snapshot (fn [context _] [:boot context])
                  source/with-context-snapshot (fn [context db _]
                                                 [:request context db tenancy/*current-principal* tenancy/*current-org*])]
      (doseq [[principal org] [[nil nil] [{} nil] [nil "tenant"] [{:user-id "alice"} "tenant"]]]
        (binding [tenancy/*current-principal* principal tenancy/*current-org* org]
          (is (= (if (or principal org) [:request ctx storage principal org] [:boot ctx])
                 (installed/prepare ctx root)))))
      (is (= {:storage storage} (installed/prepare {:storage storage} root))))))


(deftest cloned-templates-replay-their-own-type-declarations
  (let [catalog {:branch (random-uuid) :fn [{:id (random-uuid)}] :slot [] :fn-slot [] :input-binding []}
        template {:stock-catalog catalog ::installed/type-aliases {:sample-items [:list :text]
                                                                   :sample/sample-items [:list :text]}}]
    (dotimes [_ 2]
      (binding [types/*type-aliases-override* (atom {})]
        (is (not (types/alias-registered? :sample-items)))
        (installed/bind-context {} (Object.) template)
        (is (= [:list :text] (types/resolve-alias :sample-items)))
        (is (= [:list :text] (types/resolve-alias :sample/sample-items)))))))
