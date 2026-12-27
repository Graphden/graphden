(ns graphden.input.migration-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.artifact-edn :as artifact-edn]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids])
  (:import
    (java.io
      StringReader
      StringWriter)
    (java.sql
      Timestamp)
    (java.time
      Instant)))


(defn- fixture
  []
  (let [[owner child type field membership binding branch version] (repeatedly 8 random-uuid)
        ts (Timestamp/from (Instant/parse "2026-11-09T01:00:00.123456789Z"))]
    {:fn [{:id owner :name "base" :return-type-fn-id type}
          {:id child :name "child" :parent-ids [owner]} {:id type :name "text"}]
     :slot [{:id field :name "value" :type-fn-id type}]
     :fn-slot [{:id membership :fn-id owner :slot-id field :position 0}]
     :fn-slot-version [{:id version :fn-slot-id membership :fn-id owner :slot-id field
                        :branch-id branch :created-at ts :position 0}]
     :fn-version [{:id (random-uuid) :fn-id owner :name "base" :branch-id branch
                   :created-at ts :return-type-fn-id type}
                  {:id (random-uuid) :fn-id child :name "child" :branch-id branch :created-at ts}]
     :binding [{:id binding :fn-id owner :slot-id field :value-present true :value {:ref nil :value false}}]}))


(deftest edn-comparison-retains-representation-inside-maps
  (let [owner #uuid "28fb1167-ef10-42d0-86c0-c577ac882567"
        address [owner [:text]]
        first-key (keyword "a/b" "c")
        second-key (keyword "a" "b/c")]
    (is (migration/same-edn? (array-map :owner owner address ["abc" 23])
                             (array-map address ["abc" 23] :owner owner)))
    (is (migration/same-edn? {:value #{:a :b}} {:value #{:b :a}}))
    (is (migration/same-edn? #{address [owner [:other]]} #{[owner [:other]] address}))
    (is (not (migration/same-edn? #{address} #{(apply list address)})))
    (is (not (migration/same-edn? #{address} #{[owner '(:text)]})))
    (is (not (migration/same-edn? {:value 1} (sorted-map "value" 1))))
    (is (not (migration/same-edn? (array-map first-key 1 second-key 2)
                                  (array-map second-key 2 first-key 1))))
    (is (not (migration/same-edn? {:value [1]} {:value '(1)})))
    (is (not (migration/same-edn? {:value [2M]} {:value [2.0M]})))
    (is (not (migration/same-edn? {:value 0.0} {:value -0.0})))
    (is (not (migration/same-edn? {:value nil} {:value false})))))


(deftest fingerprints-retain-collection-kind-and-submillisecond-time-test
  (let [source (fixture)
        changed-time (update-in source [:fn-version 0 :created-at]
                                #(Timestamp/from (Instant/.plusNanos (Timestamp/.toInstant %) 1)))]
    (is (not= (migration/fingerprint source) (migration/fingerprint changed-time)))
    (is (not= (migration/fingerprint (assoc-in source [:binding 0 :value] #{1 2}))
              (migration/fingerprint (assoc-in source [:binding 0 :value] [1 2]))))
    (is (not= (migration/fingerprint (assoc-in source [:binding 0 :value] {:k 1}))
              (migration/fingerprint (assoc-in source [:binding 0 :value] [:map [[:k 1]]]))))
    (let [value (assoc-in source [:binding 0 :value] {:lang "русский" :code ["🧪" :ok nil]})]
      (is (= (ids/digest-hex "SHA-256" (migration/canonical-edn value))
             (migration/canonical-sha256 value))))))


(deftest streamed-installation-preserves-tagged-values-and-collection-shapes
  (let [at (Instant/parse "2026-11-09T01:00:00.123456789Z")
        timestamp (Timestamp/from at)
        data {:catalog {:fn [{:at at :history (list timestamp nil false) :label "π\n\""}]}
              :mapping {[(random-uuid) []] #{:alpha :beta}}}
        out (StringWriter.)]
    (binding [*print-length* 1 *print-level* 1 *print-meta* true *print-readably* false]
      (artifact-edn/write-one! out data))
    (let [read-back (artifact-edn/read-one (StringReader. (str out)))]
      (is (= data read-back))
      (is (list? (get-in read-back [:catalog :fn 0 :history])))
      (is (= (migration/canonical-sha256 data) (migration/canonical-sha256 read-back))))))


(deftest target-snapshot-orders-ids-lexically-after-overlays
  (let [early #uuid "10000000-0000-0000-8000-000000000000"
        late #uuid "f0000000-0000-0000-0000-000000000000"
        first-row {:id early :name "changed"}
        last-row {:id late :name "added"}
        source {:fn [{:id late} {:id early}] :ns [{:id early}]}
        plan {:changes {:fn [first-row {:id late :name "superseded"}]}
              :additions {:fn [last-row]}}]
    (is (= {:fn [first-row last-row] :ns (:ns source)}
           (migration/target-snapshot source plan)))))


(deftest replay-reuses-only-identical-tables-within-one-plan
  (let [id (random-uuid)
        source {:fn [{:id id}] :slot [{:id id}]}
        plan {:changes {:fn [{:id id :constraint [:a]}] :slot []}}
        edited (assoc-in plan [:changes :fn 0 :constraint] '(:a))]
    (binding [migration/*target-tables* (atom {})]
      (let [first-view (migration/target-snapshot source plan)
            changed (migration/target-snapshot source edited)]
        (is (identical? (:slot first-view) (:slot changed)))
        (is (list? (get-in changed [:fn 0 :constraint])))
        (is (vector? (get-in first-view [:fn 0 :constraint])))
        (is (= :new (get-in (migration/target-snapshot (assoc-in source [:slot 0 :name] :new) edited)
                            [:slot 0 :name])))
        (is (= :last (get-in (migration/target-snapshot source (assoc-in edited [:additions :fn] [{:id id :name :last}]))
                             [:fn 0 :name])))
        (is (= 2 (count @migration/*target-tables*)))))
    (is (nil? migration/*target-tables*))))


(deftest streamed-fingerprints-use-the-original-table-format
  (let [field (random-uuid)
        row {:id (random-uuid) :fn-id (random-uuid) :scope-path [] :target-path [field]
             :value-present true :expression-kind "value" :value {:missing nil :items [false "🧪"]}}
        source (assoc (fixture) :branch [] :input-binding [row])
        raw (-> source
                (update :fn reverse)
                (assoc-in [:fn-version 0 :description] nil)
                (assoc-in [:input-binding 0 :target-path] [(str field)]))
        expected (migration/canonical-sha256 (update-vals source #(sort-by (comp str :id) %)))]
    (is (= (migration/canonical-sha256 {}) (migration/fingerprint {})))
    (is (= expected (migration/fingerprint raw)))
    (is (= expected (binding [*print-level* 1 *print-length* 1] (migration/fingerprint source))))
    (is (not= expected (migration/fingerprint (update-in raw [:input-binding 0 :value] dissoc :missing))))))
