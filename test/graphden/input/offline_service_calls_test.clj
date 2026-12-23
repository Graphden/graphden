(ns graphden.input.offline-service-calls-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-service-calls :as service]
    [graphden.packages.records.ids :as ids]))


(deftest only-an-inherited-copy-of-the-preset-method-can-be-removed
  (let [id (ids/fn-id "web.service" :service-get)
        [parent input inherited native input-alias] (repeatedly 5 random-uuid)
        duplicate {:id (random-uuid) :position 0 :slot-id native}
        member {:id (random-uuid) :position 0 :slot-id input-alias}
        index {:fns {id {:input-type-fn-id input :parent-ids [parent]}
                     parent {:input-type-fn-id inherited}}
               :members {input [member duplicate] inherited [member]}
               :fields {input-alias {:source-slot-id native :name "method"} native {:name "method"}}
               :bindings {parent [{:scope-path [] :target-path [input-alias] :value-present true :value "get"}]}}]
    (is (= duplicate (#'service/duplicate-method index id)))
    (doseq [changed [(assoc-in index [:bindings parent 0 :value] "post")
                     (assoc-in index [:bindings id] [{:target-path [native]}])
                     (assoc-in index [:members input 1 :input-default] "post")
                     (assoc-in index [:fields input-alias :source-slot-id] (random-uuid))]]
      (is (thrown? clojure.lang.ExceptionInfo (#'service/duplicate-method changed id))))))


(deftest reader-proof-expands-list-occurrences-and-rejects-projection-cycles
  (let [[owner item constructor edge field root] (repeatedly 6 random-uuid)
        start [[owner [constructor edge]] [field]]
        end [[owner []] [root]]
        follow #(paths/terminal % {item {:path [constructor edge]}} owner {:slot-id field :uses [item]})]
    (is (= end (follow {start end})))
    (is (thrown? clojure.lang.ExceptionInfo (follow {start end end start})))))


(deftest incomplete-service-families-preserve-the-diagnostic
  (let [plan {:exceptions [{:code :rename-projection-required :id (ids/fn-id "web.service" :service-get)}]}]
    (is (= plan (service/replay {:branch [{}]} plan {:graph {}} identity {})))))


(deftest installed-service-presets-are-proved-together
  (let [owners (set (keys @#'service/calls))
        stamp (random-uuid)
        missing (fn [& _] (paths/prove! false))]
    (is (nil? (service/installed-frames {} (disj owners (first owners)) {})))
    (is (nil? (service/installed-frames {:target {}} owners {})))
    (with-redefs-fn {#'service/duplicate-method (fn [_ id] {:fn-id stamp :id id})
                     #'service/proposal missing}
      #(is (nil? (service/installed-frames {:list-paths (delay {})} owners {}))))
    (with-redefs-fn {#'service/duplicate-method (fn [_ id] {:fn-id stamp :id id})
                     #'service/proposal (fn [& _] (throw (ex-info "unexpected" {:type :unexpected})))}
      #(is (thrown? clojure.lang.ExceptionInfo (service/installed-frames {:list-paths (delay {})} owners {}))))))
