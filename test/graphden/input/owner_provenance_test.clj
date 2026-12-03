(ns ^:serial graphden.input.owner-provenance-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-legacy-readers :as readers]
    [graphden.packages.records.parse :as parse]))


(defn- original
  [left-type]
  (let [prepared (parse/prepare-module [{:namespace "owner-provenance" :name :pair
                                         :args {:left {:type left-type :required false} :right {:type :any :required false}}
                                         :return-type :any}] {} {})]
    {:prepared prepared :owner (:fn-id (first (:fn-defs prepared)))}))


(defn- count-work
  [f]
  (let [counts (atom {:parses 0 :indexes 0 :absence-walks 0})
        parse-module parse/parse-prepared-module
        index lookups/build-lookups
        absent routes/absent-reader-ownership]
    (with-redefs [parse/parse-prepared-module (fn [& args] (swap! counts update :parses inc) (apply parse-module args))
                  lookups/build-lookups (fn [& args] (swap! counts update :indexes inc) (apply index args))
                  routes/absent-reader-ownership (fn [& args] (swap! counts update :absence-walks inc) (apply absent args))]
      (f counts))))


(deftest distinct-public-fields-share-one-original-graph-and-omission-walk
  (let [{:keys [prepared owner]} (original :any)
        roots {}]
    (count-work
      (fn [counts]
        (let [expected {:names (readers/public-input-names prepared owner roots)
                        :left (readers/public-input-receipt prepared owner roots :left)
                        :right (readers/public-input-receipt prepared owner roots :right)}]
          (is (= {:parses 3 :indexes 3 :absence-walks 2} @counts))
          (reset! counts {:parses 0 :indexes 0 :absence-walks 0})
          (let [providers (readers/owner-witnesses prepared owner roots nil)
                read-input (:source-public-input-readers providers)
                actual {:names @(:source-public-input-names providers) :left (read-input :left) :right (read-input :right)}]
            (is (= #{:left :right} (:names actual)))
            (is (= :any (get-in actual [:left :type]) (get-in actual [:right :type])))
            (is (= expected actual))
            (is (= {:parses 1 :indexes 1 :absence-walks 1} @counts))
            (is (= (:left actual) (read-input :left)))
            (is (= {:parses 1 :indexes 1 :absence-walks 1} @counts))))))))


(deftest another-immutable-owner-bundle-rebuilds-its-own-evidence
  (let [before (original :any)
        after (original :text)
        providers #(readers/owner-witnesses (:prepared %) (:owner %) {} nil)]
    (count-work
      (fn [counts]
        (let [old (providers before)
              new (providers after)]
          (is (= :any (:type ((:source-public-input-readers old) :left))))
          (is (= {:parses 1 :indexes 1 :absence-walks 1} @counts))
          (is (= :text (:type ((:source-public-input-readers new) :left))))
          (is (= :any (:type ((:source-public-input-readers new) :right))))
          (is (= {:parses 2 :indexes 2 :absence-walks 2} @counts))
          (is (= :any (:type ((:source-public-input-readers old) :left))))
          (is (= {:parses 2 :indexes 2 :absence-walks 2} @counts)))))))
