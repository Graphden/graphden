(ns graphden.input.offline-test-selection
  "Keep the checked test selection index at its archived dictionary binding."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private index-id (ids/fn-id "app.test-api" :_tests-requested-id-index))
(def ^:private predicate (ids/fn-id "app.test-api" :_tests-requested?))
(def ^:private requested-index (ids/slot-id predicate :requested-index))
(def ^:private filter-id (ids/fn-id "core.hof" :filter))
(def ^:private contract [:map [:union :null :uuid] :int])


(defn- checked-result?
  [index trusted]
  (try
    (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen index-id index) index-id trusted)]
      (and (= contract (get-in analysis [:scopes [] :signature :return]))
           (= #{:frequencies :map :coalesce :parse-uuid}
              (into #{} (map #(get-in % [:signature-source :root-entry :name])) (vals (:scopes analysis))))))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn- replay-checked-index
  [source plan trusted root stable?]
  (let [[writer & more] (filter #(= [requested-index index-id] ((juxt :slot-id :ref-fn-id) %)) (:binding source))
        owner (:fn-id writer)
        [version & later] (filter #(= (:id writer) (:binding-id %)) (:binding-version source))
        fields [:fn-id :slot-id :ref-fn-id :value-present :value :type-override-fn-id :resolver-fn-id :required :terminal]
        [original-filter] (filter #(= owner (:id %)) (:fn source))
        [pred & other] (filter #(= [owner (ids/slot-id filter-id :pred)] ((juxt :fn-id :slot-id) %)) (:binding source))]
    (if (and writer (empty? more) version (empty? later) (nil? (:deleted-at version))
             (= (:branch-id version) root)
             (uuid? (:change-id version)) (pos-int? (:change-revision version)) (nil? (:org-id writer))
             (= [owner requested-index index-id false nil nil nil nil nil] (mapv writer fields) (mapv version fields))
             (= [filter-id] (:parent-ids original-filter)) (nil? (:org-id original-filter))
             (= predicate (:ref-fn-id pred)) (empty? other)
             (stable? owner version))
      (let [index (ordinary/index-target source plan)
            id (:id writer)
            [row & duplicates] (filter #(= id (:id %)) (get-in plan [:additions :input-binding]))
            [stamp & other-stamps] (filter #(= id (:input-binding-id %)) (get-in plan [:additions :input-binding-version]))
            type-id (migration/derived-id :archived-requested-index-domain contract)
            stamp-fields [:branch-id :change-id :change-revision :created-at :author-id :author-label]]
        (if (and (= [owner [] [requested-index] "ref" index-id nil]
                    (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id :type-override-fn-id]))
                 (empty? duplicates) stamp (empty? other-stamps)
                 (= (:id version) (:id stamp))
                 (= (mapv version stamp-fields) (mapv stamp stamp-fields))
                 (nil? (get-in index [:fns type-id]))
                 (checked-result? index trusted))
          (let [type-row {:id type-id :parent-ids [] :constraint contract}
                type-stamp (assoc (select-keys stamp stamp-fields)
                                  :id (migration/derived-id :archived-requested-index-domain-version type-id (:id stamp))
                                  :fn-id type-id :constraint contract)
                attach (fn [id-key rows]
                         (mapv #(cond-> % (= id (id-key %)) (assoc :type-override-fn-id type-id)) rows))]
            (-> plan
                (update-in [:additions :fn] conj type-row)
                (update-in [:additions :fn-version] conj type-stamp)
                (update-in [:additions :input-binding] (partial attach :id))
                (update-in [:additions :input-binding-version] (partial attach :input-binding-id))))
          plan))
      plan)))


(defn replay-index
  [source plan trusted]
  (replay-checked-index source plan trusted (get-in source [:branch 0 :id]) (constantly true)))


(defn installed-index
  "Prove the installed producer and its callback already existed at the
   writer event. Only return the generated annotation for that exact row."
  [source plan trusted root fixed stock]
  (let [candidate (replay-checked-index source plan trusted root
                                        (fn [owner version] (@fixed owner version)))]
    (when-not (identical? plan candidate)
      (let [type-id (migration/derived-id :archived-requested-index-domain contract)
            [row & more] (filter #(= type-id (:type-override-fn-id %)) (get-in candidate [:additions :input-binding]))
            id (:id row)]
        (when (and row (empty? more) (= type-id (get-in stock [:by-id id :type-override-fn-id]))
                   (= contract (get-in stock [:fns type-id :constraint])))
          {:plan candidate :annotation [id type-id]})))))
