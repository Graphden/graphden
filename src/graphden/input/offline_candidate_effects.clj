(ns graphden.input.offline-candidate-effects
  "Share the candidate snapshot and preserve the per-row callback item."
  (:require
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private crud (partial ids/fn-id "web.crud"))
(def ^:private predicate (crud :_anon-dedc8cf580e5e1fc))
(def ^:private info (crud :_types-candidates-info))
(def ^:private mapper (crud :_types-candidates-mapped))


(def ^:private type-expression (ids/fn-id "core.refinements" :type-expression))
(def ^:private compare-id (crud :_types-candidates-expected-identity?))
(def ^:private result (crud :_types-candidates-apply))


(defn- operands
  [idx]
  (let [values (:ref-fn-id (paths/local-row idx result (paths/slot idx result "vals")))
        expected (paths/local-row idx values (paths/slot idx values "item-1"))
        literal (paths/local-row idx compare-id (paths/slot idx compare-id "b"))]
    (prove! (and (= ["ref" (crud :_types-candidates-apply-expected)] ((juxt :expression-kind :ref-fn-id) expected))
                 (= ["value" true :fn-ref] ((juxt :expression-kind :value-present :value) literal))))
    [expected literal]))


(defn- pin
  [plan row]
  (let [annotate (fn [copy]
                   (let [shape (juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present :value)]
                     (prove! (and (= (shape row) (shape copy)) (nil? (:type-override-fn-id copy))))
                     (assoc copy :type-override-fn-id type-expression)))]
    (-> plan
        (update-in [:additions :input-binding] changes/revise :id (:id row) annotate)
        (update-in [:additions :input-binding-version] changes/revise :input-binding-id (:id row) annotate))))


(defn- proposal
  [idx graph _ original _]
  (let [input (get-in idx [:fns predicate :input-type-fn-id])
        input-read (fn [k] (one (original #(:readers (routes/supplied-reader-ownership graph predicate k)))))
        snapshot (input-read :snapshot)
        item (input-read :item)
        allowed (input-read :allowed-effects)
        via (:uses snapshot)
        callers (get (public/callers idx #{predicate}) predicate)
        [row n] (one (filter #(= [(:slot-id snapshot)] (:target-path (first %))) callers))
        prior (dissoc row :author-id :author-label)
        prefix (subvec (:scope-path row) 0 n)
        share (fn [position {:keys [name slot-id]}]
                (prove! (= slot-id (paths/slot idx info (clojure.core/name name))))
                {:member {:id (ids/fn-slot-id input slot-id) :fn-id input :slot-id slot-id :position position}
                 :rows [(paths/project predicate slot-id [via [slot-id]])]})]
    (prove! (every? #(= type-expression (:type-override-fn-id %)) (operands idx)))
    (prove! (and (= [predicate [] (paths/slot idx predicate "allowed-effects")] ((juxt :fn-id :uses :slot-id) allowed))
                 (= info (:fn-id snapshot) (:fn-id item))
                 (= via (:uses item)) (= 2 (count via) (count callers))
                 (= [mapper "projection" [] [(:slot-id snapshot)] (into prefix via)]
                    ((juxt :fn-id :expression-kind :projection-scope-path :projection-path :scope-path) prior))
                 (some (fn [[r _]]
                         (= [mapper prefix [(:slot-id allowed)] [(paths/slot idx mapper "allowed-effects")]]
                            ((juxt :fn-id :scope-path :target-path :projection-path) r))) callers)))
    [{:changes [(share 2 snapshot) (share 3 item)]
      :moves [{:move [prior (assoc prior :scope-path prefix)]}]
      :callers [(crud :_types-candidates-effects-ok?) (crud :_types-candidates-row-ok?) mapper result
                (ids/fn-id "app.routes" :api-types-candidates)]}]))


(defn replay
  [source plan history original trusted]
  (if (and (:graph history) (= 1 (count (:branch source)))
           (some #(= [:rename-projection-required predicate] ((juxt :code :id) %)) (:exceptions plan)))
    (try
      (let [base (reduce pin plan (operands (ordinary/index-target source plan)))
            candidate (mounted/replay source base history original trusted
                                      {:operations {predicate true} :observe-at proposal :labels [:allowed-effects :snapshot :item]
                                       :version-kind :candidate-effects})]
        (if (identical? candidate base) plan candidate))
      (catch clojure.lang.ExceptionInfo error
        (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
    plan))
