(ns structured-input-provision-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.migration :as migration]
    [graphden.input.provision :as provision]
    [graphden.storage.postgres.core :as pg]
    [next.jdbc :as jdbc]))


(deftest reject-before-opening-the-database
  (let [config {:jdbc-url "jdbc:postgresql://localhost/example" :username "test" :password "test"}
        called? (atom false)
        attempt (fn [opts pin]
                  (try (provision/provision! opts {} pin)
                       (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (with-redefs [pg/create-storage (fn [_] (reset! called? true))]
      (doseq [field (keys config)]
        (is (= :missing-postgres-settings (attempt (dissoc config field) "wrong"))))
      (is (= :image-mismatch (attempt config "wrong")))
      (is (= :image-mismatch (attempt config (migration/fingerprint {}))))
      (is (false? @called?)))))


(deftest require-an-explicitly-empty-schema
  (doseq [row [nil {} {:pristine false}]]
    (with-redefs [jdbc/execute-one! (fn [_ _] row)]
      (is (thrown? clojure.lang.ExceptionInfo (#'provision/require-empty-schema! {}))))))
