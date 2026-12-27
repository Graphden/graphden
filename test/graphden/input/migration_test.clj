(ns graphden.input.migration-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.artifact-edn :as artifact-edn]
    [graphden.input.migration :as migration]
    [graphden.input.offline :as offline]
    [graphden.input.offline-revisions :as revisions]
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


(deftest persist-and-restore-only-proved-nullary-handler-parameters
  (let [[handler version other descriptor] (repeatedly 4 random-uuid)
        plan {:mapping {:inferred-nullary-handlers #{handler}}}
        updates (partial #'offline/editable-function-fields plan)]
    (is (= [{:id handler :input-type-fn-id nil :lambda-params []}
            {:id other :input-type-fn-id descriptor}]
           (updates :fn [{:id handler :lambda-params []}
                         {:id other :input-type-fn-id descriptor :lambda-params ["request"]}])))
    (is (= [{:id version :input-type-fn-id nil :lambda-params []}]
           (updates :fn-version [{:id version :fn-id handler :lambda-params []}])))
    (is (= [{:id handler :input-type-fn-id nil :lambda-params nil}]
           (updates :fn [{:id handler}])))
    (is (= [{:id version :input-type-fn-id nil :lambda-params nil}]
           (updates :fn-version [{:id version :fn-id handler :lambda-params nil}])))))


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


(deftest deterministic-origins-inheritance-and-projection-test
  (let [source (fixture)
        plan (migration/plan source)
        binding (first (:binding source))
        migrated (first (get-in plan [:additions :input-binding]))]
    (is (= [] (:exceptions plan)))
    (is (= plan (migration/plan (into {} (map (fn [[k v]] [k (vec (reverse v))])) source))))
    (is (= 2 (count (get-in plan [:additions :fn]))))
    (is (= 2 (count (get-in plan [:additions :fn-slot]))))
    (is (= 1 (count (get-in plan [:additions :input-binding]))))
    (is (= binding (migration/legacy-binding migrated)))
    (is (= (:id binding)
           (migration/binding-origin plan [(:fn-id binding) []] [(:slot-id binding)])))))


(deftest timestamps-and-literal-nil-survive-artifact-text-test
  (let [artifact (offline/artifact (fixture))
        decoded (offline/decode (offline/encode artifact))]
    (is (= artifact decoded))
    (is (= (get-in artifact [:plan :source-fingerprint])
           (migration/fingerprint (:source decoded)))))
  (is (thrown? RuntimeException (offline/decode "#=(System/exit 1)"))))


(deftest unsupported-forms-are-blocking-reports-test
  (let [source (fixture)
        sources [(assoc-in source [:binding 0 :list-append] true)
                 (assoc-in source [:slot 0 :source-slot-id] (random-uuid))
                 (assoc-in source [:binding 0 :slot-id] (random-uuid))
                 (assoc-in source [:binding 0 :value-present] false)
                 (assoc-in source [:fn-slot-version 0 :fn-id] (random-uuid))]]
    (doseq [unsupported sources]
      (let [artifact (offline/artifact unsupported)]
        (is (seq (get-in artifact [:plan :exceptions])))
        (is (nil? (:target-fingerprint artifact)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unsupported definitions"
              (offline/apply! nil artifact)))))))


(deftest new-nested-bindings-have-no-fake-legacy-projection-test
  (doseq [row [{:scope-path [] :target-path [(random-uuid) (random-uuid)]}
               {:scope-path [] :target-path [(random-uuid)] :expression-kind "projection"
                :projection-scope-path [] :projection-path [(random-uuid)]}
               {:scope-path [] :target-path [(random-uuid)] :expression-kind "unknown"}]]
    (is (thrown? clojure.lang.ExceptionInfo (migration/legacy-binding row)))))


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


(deftest artifact-reader-requires-exactly-one-safe-form-test
  (doseq [text ["" "{} {}" "{} trailing" "#unknown/tag {}" "#=(+ 1 2)"]]
    (is (thrown? RuntimeException (offline/decode text))))
  (is (= {} (offline/decode "{} ; trailing comment\n"))))


(deftest artifact-and-origin-identity-ignore-repl-print-limits-test
  (let [source (fixture)
        artifact (offline/artifact source)
        encoded (offline/encode artifact)
        origin (migration/derived-id :example [1 2 3])]
    (binding [*print-length* 1 *print-level* 1 *print-meta* true *print-readably* false]
      (is (= (:source-fingerprint (:plan artifact)) (migration/fingerprint source)))
      (is (= artifact (offline/artifact source)))
      (is (= encoded (offline/encode artifact)))
      (is (= origin (migration/derived-id :example [1 2 3]))))))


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


(deftest list-operand-addresses-must-be-unambiguous-in-every-version
  (let [[owner edge field item other] (repeatedly 5 random-uuid)
        row {:id item :fn-id owner :scope-path [edge] :target-path [field]}
        version (assoc row :id (random-uuid) :input-binding-id item)
        plan {:mapping {:binding-origins {}}
              :additions {:input-binding [row] :input-binding-version [version]}}
        source {:binding-list-item [{:id item :binding-id edge}]}
        replay #(revisions/list-operand-origins source %)
        origin #(migration/binding-origin (replay %) [owner [edge]] [field])]
    (is (= item (origin plan)))
    (is (empty? (get-in plan [:mapping :binding-origins])))
    (is (nil? (origin (assoc-in plan [:mapping :binding-origins [[owner []] [field]]] item))))
    (is (= (replay plan) (replay (replay plan))))
    (is (nil? (origin (assoc-in plan [:additions :input-binding-version 0 :scope-path] []))))
    (is (nil? (origin (update-in plan [:additions :input-binding] conj (assoc row :id other)))))
    (is (nil? (origin (assoc-in plan [:additions :input-binding 0 :id] other))))
    (is (= other (origin (assoc-in plan [:mapping :binding-origins [[owner [edge]] [field]]] other))))))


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


(deftest guarded-calls-have-origins-before-package-replay
  (let [[owner field item other] (repeatedly 4 random-uuid)
        row {:id item :fn-id owner :scope-path [] :target-path [field]}
        address [[owner []] [field]]
        plan {:mapping {:binding-origins {}}
              :additions {:input-binding [row] :input-binding-version [(assoc row :input-binding-id item)]}}
        origins (fn [plan target]
                  (get-in (#'offline/guarded-origins {:binding-list-item [{:id item :ref-fn-id target}]} plan)
                          [:mapping :binding-origins address]))]
    (doseq [operation [:_inline-bind-apply :_create-secret-apply]]
      (let [target (ids/fn-id "app.secrets" operation)]
        (is (= item (origins plan target)))
        (is (nil? (origins (update-in plan [:additions :input-binding] conj (assoc row :id other)) target)))
        (is (nil? (origins (assoc-in plan [:additions :input-binding-version 0 :scope-path] [other]) target)))))
    (is (nil? (origins plan other)))))


(deftest insert-keeps-ownership-and-authorship-on-their-own-tables
  (let [base {:id (random-uuid) :org-id (random-uuid)}
        version {:id (random-uuid) :author-id "owner" :author-label "Owner"}]
    (doseq [entity [:fn-slot :input-binding]]
      (is (= [base] (#'offline/insert-rows entity [(assoc base :author-id nil :author-label nil)])))
      (is (thrown? clojure.lang.ExceptionInfo (#'offline/insert-rows entity [version]))))
    (doseq [entity [:fn-slot-version :input-binding-version]]
      (is (= [version] (#'offline/insert-rows entity [(assoc version :org-id nil)])))
      (is (thrown? clojure.lang.ExceptionInfo (#'offline/insert-rows entity [base]))))))
