(ns graphden.test-infra.installed-stock-test
  (:require
    [clojure.test :refer [deftest is]]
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
