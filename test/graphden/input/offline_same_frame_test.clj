(ns graphden.input.offline-same-frame-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.offline :as offline]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]))


(defn- snapshot
  [forms rewrite]
  (let [rows (->> (parse/parse-prepared-module (parse/prepare-module forms {} {}))
                  (group-by :kind)
                  rewrite)
        branch (random-uuid)
        stamp {:branch-id branch :change-id (random-uuid) :change-revision 1 :created-at (java.util.Date. 1)}]
    (reduce (fn [snapshot kind]
              (let [fk (keyword (str (name kind) "-id")) versions (keyword (str (name kind) "-version"))]
                (assoc snapshot versions (mapv #(assoc (merge % stamp) fk (:id %) :id (random-uuid)) (rows kind)))))
            (assoc rows :branch [{:id branch}]) [:fn :fn-slot :binding])))


(deftest original-same-frame-writer-keeps-the-physical-native-reader
  (let [module "test.local-source"
        id (partial ids/fn-id module)
        owner (id :configured)
        foreign (ids/slot-id (id :foreign) :value)
        native (ids/slot-id (id :consume) :value)
        writer (random-uuid)
        forms [{:name :foreign :args {:value {:type :text}} :return-type :text}
               {:name :consume :args {:value {:type :text}} :return-type :text}
               {:name :produce :return-type :text}
               {:name :configured :parent :consume :args {:value :produce}}
               {:name :inherited :parent :configured}]
        source (snapshot (mapv #(assoc % :namespace module) forms)
                         #(update % :binding (fn [rows]
                                               (mapv (fn [row]
                                                       (if (= owner (:fn-id row))
                                                         (assoc row :id writer :slot-id foreign)
                                                         row)) rows))))
        plan (:plan (offline/artifact source))
        bindings (get-in plan [:additions :input-binding])
        original (first (filter #(= writer (:id %)) bindings))
        reads (filter #(= [owner [] [native]] ((juxt :fn-id :scope-path :target-path) %)) bindings)
        stamps [:branch-id :change-id :change-revision :created-at]
        version (first (filter #(= writer (:binding-id %)) (:binding-version source)))
        competing (-> version (assoc :id (random-uuid) :binding-id (random-uuid) :slot-id native))
        invalid (:plan (offline/artifact (update source :binding-version conj competing)))]
    (is (empty? (:exceptions plan)) (pr-str (:exceptions plan)))
    (is (= [owner [] (id :produce)] (mapv original [:fn-id :scope-path :ref-fn-id])))
    (is (= 1 (count reads)))
    (is (= (:target-path original) (:projection-path (first reads))))
    (is (= (select-keys version stamps)
           (select-keys (first (filter #(= (:id (first reads)) (:input-binding-id %))
                                       (get-in plan [:additions :input-binding-version]))) stamps)))
    (is (some #(= [:cross-reference-input writer] ((juxt :code :id) %)) (:exceptions invalid)))
    (is (not-any? #(= [owner [] [native]] ((juxt :fn-id :scope-path :target-path) %))
                  (get-in invalid [:additions :input-binding])))))
