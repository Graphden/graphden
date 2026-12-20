(ns graphden.test-infra.installed-stock-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.stock-source :as stock]
    [graphden.test-infra.installed-stock :as installed]))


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
