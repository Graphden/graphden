(ns ^:serial graphden.input.record-default-test
  "Computed-default fixtures temporarily replace the shared fixture UUID resolver."
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.runtime :as rt]
    [graphden.input.analysis :as analysis]
    [graphden.input.compile :as compiler]
    [graphden.input.compiler-fixture :as fixture]
    [graphden.input.frame :as frame]
    [graphden.input.ir :as ir]
    [graphden.packages.records.ids :as ids]
    [graphden.types.check :as check]
    [graphden.types.validator :as validator]))


(defn- evaluate-cases
  []
  (let [root [:root []] producer [:root [:primary]]
        address (fn [& p] [root (vec p)]) source (address :primary)
        left (address :left) right (address :right)
        field (fn [[s path] k] [s (conj path k)])
        record-node (fn [address]
                      {:op :record :type {:required :text :spare :text} :default-source source
                       :fields [[:required (field address :required)] [:spare (field address :spare)]]
                       :required-fields [(field address :required)]})
        defs (into {source {:op :invoke :scope producer :target-id :producer :type {:required :text :spare :text}}}
                   (mapcat (fn [a]
                             (cons [a (record-node a)]
                                   (for [k [:required :spare]] [(field a k) {:op :supplied :type :text}]))))
                   [left right])
        calls (atom 0) supplies (atom nil) read? (atom :required)
        scopes {root {:argument-paths {:left [:left] :right [:right]}
                      :impl (fn [args _]
                              (case @read?
                                :none :skipped
                                :keys (mapv #(set (keys (rt/resolve-arg args %))) [:left :right])
                                (mapv #(get (rt/resolve-arg args %) @read?) [:left :right])))}
                producer {:argument-paths {} :impl (fn [_ _] (swap! calls inc) @supplies)}}
        program (ir/presence-program {:expressions defs :root-scope root :record-inputs #{left right}})
        leaves (set (for [a [left right] k [:required :spare]] (field a k)))
        plan {:root-scope root :expressions defs :scopes scopes :whole-record-inputs {left :keyword right :keyword}
              :frame-layouts {root {:scopes [root producer] :presence-program program :parameters leaves :required-addresses #{(field left :required) (field right :required)} :record-inputs #{left right}}}}
        run (fn [input supply demand]
              (reset! calls 0) (reset! supplies supply) (reset! read? demand)
              [(try (frame/invoke-root (frame/instantiate plan (zipmap leaves (repeat (validator/build :text))) input {}) {})
                    (catch clojure.lang.ExceptionInfo e (or (:code (ex-data e)) (:type (ex-data e)))))
               @calls])
        complete (fn [a v] {a {} (field a :required) v})]
    {:unread-fallback (run {} nil :none)
     :shared-fallback (run {} {:required "from" :spare 7} :required)
     :extras (run {} {:required "from" :extra 8} :keys)
     :validation-at-leaf (run {} {:required "from" :spare 7} :spare)
     :required-fallback (run {} {:spare "x"} :required)
     :choose-one (run (complete left "left") {:required "from"} :required)
     :both-supplied (run (merge (complete left "left") (complete right "right")) nil :required)
     :empty-override (run {left {}} {:required "from"} :required)
     :explicit-nil (run {left nil} {:required "from"} :required)}))


(deftest replace-a-whole-record-while-preserving-required-and-lazy-field-checks
  (is (= {:unread-fallback [:skipped 0]
          :shared-fallback [["from" "from"] 1]
          :extras [[#{:extra :required} #{:extra :required}] 1]
          :validation-at-leaf [:execution-error/type-mismatch 1]
          :required-fallback [:missing-required-input 1]
          :choose-one [["left" "from"] 1]
          :both-supplied [["left" "right"] 0]
          :empty-override [:missing-required-input 0]
          :explicit-nil [:unknown-supplied-address 0]}
         (evaluate-cases))))


(defn- computed-record-default
  [source-type]
  (let [native (ids/fn-id "test.record-default" :consumer)
        original-id fixture/id]
    (with-redefs [fixture/id (fn [value]
                               (cond
                                 (= :root value) native
                                 (= [:root [:record]] value) (ids/slot-id native :record)
                                 :else (original-id value)))]
      (let [definitions {:root {:input {:record {:required :text :spare :text} :value source-type}
                                :optional #{[:record]} :return :any
                                :bindings {[:value] {:ref :producer}}}
                         :producer {:input {} :return source-type}}
            {context :context} (fixture/model definitions :root)
            row {:id (random-uuid) :fn-id native :scope-path [] :target-path (fixture/field-path :root [:record])
                 :value-present false :projection-scope-path [] :projection-path (fixture/field-path :root [:value])}
            context (assoc-in context [:bindings (:id row)] row)
            checked (analysis/analyze-effective-input context native {:check-expression check/check-input-binding})
            calls (atom 0) stored (atom nil) demand (atom nil)
            functions {:producer (fn [_ _] (swap! calls inc) @stored)
                       :root (fn [args _]
                               (if (= :none @demand) :skipped
                                   (get (rt/resolve-arg args :record) @demand)))}
            implementations (-> (fixture/implementations definitions functions)
                                (assoc-in [native :root-entry :fn-id] native)
                                (assoc-in [native :root-entry :namespace] "test.record-default")
                                (assoc-in [native :root-entry :name] :consumer)
                                (assoc-in [native :root-entry :effects] #{}))
            invoke (compiler/compile-named checked {:context context :snapshot-id (:snapshot-id context)
                                                    :allow-fn? (constantly true) :implementations implementations})]
        (fn [input value read-field]
          (reset! calls 0) (reset! stored value) (reset! demand read-field)
          [(try (invoke input nil)
                (catch clojure.lang.ExceptionInfo error
                  (or (:code (ex-data error)) (:type (ex-data error)))))
           @calls])))))


(deftest computed-untyped-record-defaults-retain-lazy-typed-leaves
  (let [invoke (computed-record-default :any)]
    (is (= ["ready" 1] (invoke {} {:required "ready" :spare 7} :required)))
    (is (= [:execution-error/type-mismatch 1] (invoke {} {:required "ready" :spare 7} :spare)))
    (is (= [:missing-required-input 1] (invoke {} {:spare "unused"} :required)))
    (is (= [:missing-required-input 1] (invoke {} "invalid record" :required)))
    (is (= [:skipped 0] (invoke {} nil :none)))
    (is (= ["override" 0] (invoke {:record {:required "override" :spare "ok"}} nil :required))))
  (is (= :unproved-whole-record-default
         (try (computed-record-default :text) nil
              (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))


(deftest computed-record-defaults-check-narrowed-fields-only-when-demanded
  (let [invoke (computed-record-default {:required [:union :null :text] :spare :text})]
    (is (= ["ready" 1] (invoke {} {:required "ready" :spare "valid"} :required)))
    (is (= [:execution-error/type-mismatch 1] (invoke {} {:required nil :spare "valid"} :required)))
    (is (= ["valid" 1] (invoke {} {:required nil :spare "valid"} :spare)))
    (is (= [:skipped 0] (invoke {} {:required nil :spare "valid"} :none)))
    (is (= ["override" 0] (invoke {:record {:required "override" :spare "valid"}} nil :required))))
  (doseq [source-type [{:required :int :spare :text} {:spare :text}]]
    (is (= :unproved-whole-record-default
           (try (computed-record-default source-type) nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))


(deftest computed-dictionaries-retain-the-record-default-checks
  (doseq [source-type [:jsonb [:map :keyword :any] [:union :null [:list :any] [:map :keyword :any]]]]
    (let [invoke (computed-record-default source-type)]
      (is (= ["ready" 1] (invoke {} {:required "ready" :spare 7} :required)))
      (is (= [:execution-error/type-mismatch 1] (invoke {} {:required "ready" :spare 7} :spare)))
      (is (= [:missing-required-input 1] (invoke {} {:spare "unused"} :required)))
      (is (= [:skipped 0] (invoke {} nil :none)))
      (is (= ["override" 0] (invoke {:record {:required "override" :spare "valid"}} nil :required)))))
  (doseq [source-type [[:list :any] [:map :text :any] [:map :keyword :int]]]
    (is (= :unproved-whole-record-default
           (try (computed-record-default source-type) nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))
