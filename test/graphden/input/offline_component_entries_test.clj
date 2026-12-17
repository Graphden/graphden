(ns graphden.input.offline-component-entries-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-component-entries :as entries]
    [graphden.input.offline-public-aliases :as aliases]
    [graphden.input.offline-public-readers :as readers]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(deftest promotion-keeps-the-projection-and-version-identities
  (let [[parent child slot usage target revision] (repeatedly 6 random-uuid)
        row (paths/project child slot [[usage] [target]])
        id (:id row)
        stamp {:branch-id (random-uuid) :change-id (random-uuid) :change-revision 7}
        source {:fn-version (mapv #(assoc stamp :fn-id %) [parent child])}
        history (merge row stamp {:id revision :input-binding-id id})
        index {:by-id {id row}}
        origin (fn [owner] [[owner [usage]] [target]])
        plan {:mapping {:binding-origins {(origin child) id}}
              :additions {:input-binding [row] :input-binding-version [history]}}
        promote (fn [s p]
                  (#'entries/promote s p index [{:child child :rows [(assoc row :fn-id parent)]}]))
        result (promote source plan)]
    (is (= {(origin parent) id} (get-in result [:mapping :binding-origins])))
    (is (= [(assoc row :fn-id parent)] (get-in result [:additions :input-binding])))
    (is (= [(assoc history :fn-id parent)] (get-in result [:additions :input-binding-version])))
    (is (thrown? clojure.lang.ExceptionInfo (promote (assoc source :binding [{:id id}]) plan)))
    (is (thrown? clojure.lang.ExceptionInfo (promote (assoc-in source [:fn-version 1 :change-revision] 8) plan)))
    (is (thrown? clojure.lang.ExceptionInfo (promote source (assoc-in plan [:mapping :binding-origins (origin parent)] id))))
    (is (thrown? clojure.lang.ExceptionInfo (promote source (update-in plan [:additions :input-binding-version] conj history))))))


(deftest inherited-fields-require-the-same-physical-domain-and-single-reader
  (let [[parent child record slot usage target physical] (repeatedly 7 random-uuid)
        row (paths/project child slot [[usage] [target]])
        field {:name "inputs" :type-fn-id physical}
        idx {:fields {slot field} :bindings {child [row]}}
        item {:slot field :member {:fn-id record} :rows [(paths/project parent (random-uuid) [[usage] [target]])]}
        inherit #(#'entries/inherited % child item)
        result (inherit idx)]
    (is (= (ids/fn-slot-id record slot) (get-in result [:member :id])))
    (is (= [(assoc row :fn-id parent)] (:rows result)))
    (is (thrown? clojure.lang.ExceptionInfo (inherit (assoc-in idx [:fields slot :type-fn-id] (random-uuid)))))
    (is (thrown? clojure.lang.ExceptionInfo (inherit (update-in idx [:bindings child] conj row))))
    (is (thrown? clojure.lang.ExceptionInfo (inherit (assoc-in idx [:bindings child 0 :projection-scope-path] [usage]))))))


(deftest a-hidden-child-cell-is-forwarded-without-publishing-its-name
  (let [[parent child record slot usage target physical id] (repeatedly 8 random-uuid)
        cell (migration/derived-id :lexical-field id)
        writer {:id id :fn-id child :scope-path [] :target-path [cell]
                :expression-kind "ref" :ref-fn-id (random-uuid)}
        reader (paths/project child cell [[usage] [target]])
        idx {:fields {cell {:name (str "$lexical-" id) :type-fn-id physical}}
             :bindings {child [reader writer]}}
        item {:slot {:id slot :name "inputs" :type-fn-id physical}
              :member {:fn-id record :slot-id slot}
              :rows [(paths/project parent slot [[usage] [target]])]}
        inherit #(#'entries/inherited % child item)
        result (inherit idx)]
    (is (= (:member item) (:member result)))
    (is (= [(assoc reader :fn-id parent :projection-path [slot])] (:rows result)))
    (is (= [child [] [slot] [] [cell]]
           (mapv (:forward result) [:fn-id :scope-path :target-path :projection-scope-path :projection-path])))
    (is (= result (inherit (assoc-in idx [:bindings child 0 :author-label] "historical"))))
    (is (thrown? clojure.lang.ExceptionInfo (inherit (assoc-in idx [:bindings child 1 :id] (random-uuid)))))
    (is (thrown? clojure.lang.ExceptionInfo (inherit (assoc-in idx [:fields cell :name] "other"))))))


(deftest lexical-reader-identity-depends-on-both-writer-and-destination
  (let [[child usage target writer] (repeatedly 4 random-uuid)
        field (migration/derived-id :lexical-field writer)
        cell {:id writer :target-path [field] :scope-path [] :expression-kind "ref"}
        idx {:bindings {child [cell]}}
        row {:id (migration/derived-id :lexical-read writer [usage] [target])
             :target-path [target] :scope-path [usage] :projection-path [field]}
        matches? #(#'entries/lexical-read? idx child %)]
    (is (matches? row))
    (is (not (matches? (assoc row :id (random-uuid)))))
    (is (not (matches? (assoc row :scope-path [(random-uuid)]))))
    (is (not (matches? (assoc row :target-path [(random-uuid)]))))
    (is (not (#'entries/lexical-read? (assoc-in idx [:bindings child 0 :id] (random-uuid)) child row)))))


(deftest recovered-dependency-reads-require-original-ownership
  (let [[owner slot site extra] (repeatedly 4 random-uuid)
        first-read [[owner [site]] [slot]]
        second-read [[owner [extra]] [slot]]
        visible {:address first-read :origin-field-id slot :type :any :required false}
        edge {:from second-read :role :dependency-input :required? false}
        sites [first-read second-read]
        original (atom sites)
        complete (fn [route port]
                   (#'entries/complete-ports {:input-routes [route]} {} owner {:default [port]} {} {}))]
    (with-redefs [surface/surface-names (constantly {:names [:default] :accepted #{:default}})
                  aliases/terminal (fn [_ _ _ address] address)
                  routes/supplied-reader-ownership (constantly {:readers sites})
                  readers/ownership (fn [_ _] {:default @original})]
      (is (= [[:default [visible (assoc visible :address second-read)]]] (complete edge visible)))
      (is (thrown? clojure.lang.ExceptionInfo (complete (assoc edge :role :callback) visible)))
      (is (thrown? clojure.lang.ExceptionInfo (complete (assoc edge :required? true) visible)))
      (is (thrown? clojure.lang.ExceptionInfo (complete edge (assoc visible :type :text))))
      (reset! original [first-read])
      (is (thrown? clojure.lang.ExceptionInfo (complete edge visible))))))
