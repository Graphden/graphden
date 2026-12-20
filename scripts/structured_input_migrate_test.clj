(ns structured-input-migrate-test
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is run-tests]]
    [graphden.packages.records.ids :as ids]
    [structured-input-dry-run :as dry]
    [structured-input-inventory :as inventory]
    [structured-input-migrate :as migrate]))


(defn- repository!
  [root label blocked?]
  (fs/create-dirs root)
  (doseq [args [["init" "--quiet"]
                ["-c" "user.name=Migration Test" "-c" "user.email=migration@example.invalid"
                 "-c" "commit.gpgsign=false" "commit" "--allow-empty" "-m" "fixture"]]]
    (process/check @(process/process (into ["git"] args) {:dir (str root) :out :string :err :string})))
  (let [dir (fs/path root "resources/packages" label) file (fs/path dir "main/fns.edn")]
    (fs/create-dirs (fs/parent file))
    (spit (str (fs/path dir "package.edn")) (pr-str {:name label :dependencies [] :modules ["main"]}))
    (spit (str file) (pr-str {:namespace label :fns [(if blocked? {:name :invalid :parent :missing}
                                                         {:name :identity :args {:value :any} :return-type :any})]}))
    {:label label :root root :file file :original (slurp (str file))}))


(defn- sample
  [blocked? f]
  (fs/with-temp-dir [dir {:prefix "complete-input-migration-"}]
                    (let [repositories [(repository! (fs/path dir "one") "one" false)
                                        (repository! (fs/path dir "two") "two" blocked?)]]
                      (f dir repositories))))


(defn- generate
  [{:keys [repositories]}]
  (dry/migration-artifact (mapv #(select-keys % [:label :root]) repositories) nil))


(defn- originals?
  [repositories]
  (every? #(= (:original %) (slurp (str (:file %)))) repositories))


(defn- exercise
  [blocked? transform assertions]
  (sample blocked?
          (fn [dir repositories]
            (let [output (fs/path dir "result")
                  options {:repositories repositories :output output}
                  result (migrate/migrate! options #(transform (generate %)))]
              (assertions output result repositories)
              (is (originals? repositories))
              (is (empty? (fs/glob dir ".input-*-*")))))))


(deftest blocked-means-diagnostics-and-zero-staged-repositories
  (exercise true identity
            (fn [output result _]
              (let [diagnostic (edn/read-string (slurp (str (fs/path output "report.edn"))))]
                (is (= [:blocked 1 0] ((juxt :status :exit-code :staged-repositories) result)))
                (is (pos? (get-in diagnostic [:report :counts :blocked]))))
              (is (fs/regular-file? (fs/path output "artifact.edn")))
              (is (not (fs/exists? (fs/path output "staging")))))))


(deftest complete-multi-repository-staging-keeps-original-bytes
  (exercise false identity
            (fn [output result repositories]
              (is (= [:complete 0 2] ((juxt :status :exit-code :staged-repositories) result)))
              (doseq [{:keys [label]} repositories]
                (let [file (fs/path output "staging" label "resources/packages" label "main/fns.edn")]
                  (is (= 2 (:input-format (edn/read-string (slurp (str file))))))))
              (is (fs/regular-file? (fs/path output "staging/structured-input-complete.edn")))
              (is (thrown? clojure.lang.ExceptionInfo
                    (migrate/migrate! {:repositories repositories :output output} generate))))))


(deftest failure-in-the-second-repository-does-not-publish-the-first
  (exercise false #(assoc-in % [:modules 1 :patch :original-sha256] "tampered")
            (fn [output result _]
              (is (not= 0 (:exit-code result)))
              (is (zero? (:staged-repositories result)))
              (is (not (fs/exists? (fs/path output "staging")))))))


(deftest missing-module-coverage-cannot-be-hidden-by-zero-source-blockers
  (exercise false #(update % :modules pop)
            (fn [output result _]
              (is (= [:blocked :incomplete-migration 0] ((juxt :status :code :staged-repositories) result)))
              (is (not (fs/exists? (fs/path output "staging")))))))


(deftest conflicting-global-origin-ledger-is-rejected
  (exercise false
            (fn [artifact]
              (let [origin (first (get-in artifact [:report :packages 0 :definitions 0 :origins]))
                    report (update-in (:report artifact) [:packages 1 :definitions 0 :origins] conj (assoc origin :fn-id (random-uuid)))
                    report (assoc report :report-sha256
                                  (ids/digest-hex "SHA-256" (inventory/report-text (dissoc report :report-sha256))))]
                (assoc artifact :report report)))
            (fn [output result _]
              (is (= [:blocked :global-origin-ledger-mismatch 0] ((juxt :status :code :staged-repositories) result)))
              (is (not (fs/exists? (fs/path output "staging")))))))


(deftest incomplete-migration-reports-only-bounded-issue-identities
  (let [id (random-uuid)
        issue {:id id :fn-id "private" :code :invalid-binding :value "private"}]
    (is (= {:status :failed :staged-repositories 0 :exit-code 2
            :code :migration-incomplete :issue-count 12
            :issues (vec (repeat 10 {:id id :code :invalid-binding}))}
           (migrate/failure-report {:code :migration-incomplete :issues (repeat 12 issue)
                                    :issue-count 12 :source "private"})))))


(when (= *file* (System/getProperty "babashka.file"))
  (let [{:keys [fail error]} (run-tests 'structured-input-migrate-test)] (System/exit (+ fail error))))
