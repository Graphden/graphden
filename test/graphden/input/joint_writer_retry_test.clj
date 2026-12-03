(ns ^:serial graphden.input.joint-writer-retry-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.joint-writer-cells-test :as fixture]
    [graphden.input.source-scope :as scope]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]))


(deftest standalone-joint-proof-survives-earlier-strategy-refusal
  (let [module "test.general.writer.retry"
        target (ids/fn-id module :root)
        normal snapshot/migrate-binding]
    (doseq [outcome [:typed-throw :source-blocked]]
      (let [result (with-redefs [snapshot/migrate-binding
                                 (fn [package owner roots]
                                   (if (= target owner)
                                     (case outcome
                                       :typed-throw (throw (ex-info "initial incomplete view" {:type :types/check-failed :reason :type-mismatch}))
                                       :source-blocked {:status :blocked :blockers [{:code :scope-replay-mismatch :cause-type :input/source-scope}]})
                                     (normal package owner roots)))]
                     (fixture/fixture module))
            entry (:entry result)
            {:keys [all]} (fixture/programs result)
            expected [nil false "literal" "computed" nil false "literal" "computed"]]
        (is (= :authored-source-equivalent (:verification entry)))
        (is (seq (get-in entry [:captured-inputs :joint-writers])))
        (is (= expected ((:legacy result) {})))
        (is (= (repeat 3 expected) (mapv #((:invoke %) {} {}) all)))))))


(deftest earlier-rejection-survives-and-new-dependencies-remain-schedulable
  (let [module "test.general.writer.failure"
        root (ids/fn-id module :root)
        normal snapshot/migrate-binding
        migrate snapshot/with-migrated-bindings
        joint scope/joint-owner-value-input
        failure (ex-info "initial diagnostic" {:type :types/check-failed :reason :type-mismatch :fn-id root})
        dep (random-uuid)
        run (fn [alternative]
              (let [recorded (atom nil)]
                (try
                  (with-redefs [snapshot/migrate-binding (fn [p id r] (if (= id root) (throw failure) (normal p id r)))
                                scope/joint-owner-value-input (fn [entry & args]
                                                                (if (= root (:identity entry)) (throw alternative) (apply joint entry args)))
                                snapshot/with-migrated-bindings (fn [p ids r]
                                                                  (try (migrate p ids r)
                                                                       (catch clojure.lang.ExceptionInfo error
                                                                         (when (= [root] ids) (reset! recorded error))
                                                                         (throw error))))]
                    (fixture/fixture module))
                  (catch clojure.lang.ExceptionInfo error (reset! recorded error)))
                @recorded))]
    (is (identical? failure (run (ex-info "secondary diagnostic" {:type :input/source-scope :code :unsupported-reference-use}))))
    (let [e (run (ex-info "secondary dependency" {:type :input/source-snapshot :code :unverified-source-declaration :fn-id dep}))]
      (is (= (ex-data failure) (dissoc (ex-data e) ::snapshot/certificate-owners)))
      (is (= #{dep} (::snapshot/certificate-owners (ex-data e)))))
    (let [unexpected (ex-info "fault in implementation" {:type :review/unexpected})]
      (is (identical? unexpected (run unexpected))))))
