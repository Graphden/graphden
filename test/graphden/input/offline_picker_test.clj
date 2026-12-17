(ns graphden.input.offline-picker-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-picker :as picker]
    [graphden.packages.records.ids :as ids]))


(deftest sparse-forwarding-keeps-the-original-outer-writer
  (let [[owner caller writer field port nested-a nested-b source] (repeatedly 8 random-uuid)
        index {:by-id {caller {:ref-fn-id owner}}}
        destination (fn [edge] {:scope-path [edge] :target-path [port]})
        public {:owner owner :member {:slot-id field} :reads (mapv destination [nested-a nested-b])}
        parent-read (fn [row]
                      (assoc row :scope-path (into [caller] (:scope-path row))
                             :projection-path [source] :projection-scope-path []))
        entries (mapv parent-read (:reads public))
        other {:scope-path [] :target-path [port]}
        claim {:writer writer :reads (conj entries other)}
        [row] (remove #{other} (#'picker/relay index claim public))]
    (is (= {:id (migration/derived-id :archived-ordinary-lexical-reader writer [caller] [field])
            :scope-path [caller] :target-path [field] :projection-path [source] :projection-scope-path []}
           row))
    (is (some #{other} (#'picker/relay index claim public)))
    (is (nil? (#'picker/relay index (assoc claim :reads [(first entries) other]) public)))
    (is (nil? (#'picker/relay index (assoc-in claim [:reads 1 :projection-path] [field]) public)))
    (is (= (:reads claim) (#'picker/relay {} claim public)))))


(deftest picker-without-original-history-leaves-plan-intact
  (let [plan {:exceptions [{:code :cross-reference-input :id (random-uuid)}]}]
    (is (identical? plan (picker/replay {} plan {})))))


(deftest native-predicate-alias-is-identified-by-its-physical-source
  (let [owner (random-uuid)
        native (ids/fn-id "core.hof" :every?)
        port (ids/slot-id native :pred)
        input-alias (ids/slot-id owner :accept-item)
        allocation (ids/binding-id owner port)
        type-id (random-uuid)
        graph {:fn-map {owner {:parent-ids [native]}}
               :slot-map {input-alias {:name "accept-item" :source-slot-id port :type-fn-id type-id}
                          port {:type-fn-id type-id}}
               :binding-by-fn-slot {[owner port] {:id allocation :value-present false}}
               :fn-slots-by-fn {owner [{:slot-id input-alias}]}}
        witness #(#'picker/predicate-witness % owner input-alias allocation)]
    (with-redefs [surface/surface-names (constantly {:accepted #{:accept-item}})]
      (is (= [owner input-alias :accept-item port allocation type-id] (witness graph)))
      (is (nil? (witness (assoc-in graph [:slot-map input-alias :name] "stale-name"))))
      (is (nil? (witness (assoc-in graph [:slot-map input-alias :source-slot-id] (random-uuid)))))
      (is (nil? (witness (assoc-in graph [:binding-by-fn-slot [owner port] :value-present] true)))))
    (with-redefs [surface/surface-names (constantly {:accepted #{}})]
      (is (nil? (witness graph))))))
