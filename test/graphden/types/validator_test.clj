(ns graphden.types.validator-test
  (:require
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.input.runtime :as input]
    [graphden.types.core :as types]
    [graphden.types.validator :as validator])
  (:import
    (java.io
      ByteArrayInputStream)))


(use-fixtures :each
  (fn [t] (binding [types/*type-aliases-override* (atom {})] (t))))


(deftest validators-follow-the-declared-data-shape
  (doseq [[t value] [[:int 3] [:text "blue"] [:bool false] [:null nil]
                     [{:colors [:list :text]} {:colors ["red" "blue"]}]
                     [[:map :keyword [:union :null :int]] {:a nil :b 4}]
                     [[:refine :int [:and [:>= 0] [:<= 255]]] 128]
                     [[:refine :text [:matches "^#[a-fA-F0-9]{6}$"]] "#aabbcc"]
                     [[:secret {:color :text}] {:color "red"}]]]
    (is (= value ((validator/build t) value)))))


(deftest checking-untyped-record-fields-preserves-their-lazy-values
  (let [reads (atom 0)
        value (input/record-view {:min (input/field-cell #(do (swap! reads inc) 3))})
        type [:union :empty-map {:min :any} {:max :any}]]
    (is (validator/shallow-type? type))
    (is (not (validator/shallow-type? {:min :int})))
    (is (identical? value (validator/validate! type value)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! type {:other 1})))
    (is (zero? @reads))
    (is (= 3 (:min value)))
    (is (= 1 @reads))))


(deftest a-jsonb-union-keeps-its-authored-scalar-arms
  (let [type [:union :jsonb :keyword :uuid]
        value (random-uuid)]
    (is (= type (types/resolve-alias type)))
    (is (= type (validator/checked-type type)))
    (is (= value (validator/validate! type value)))
    (is (= :axis (validator/validate! type :axis)))
    (is (= {:value nil} (validator/validate! type {:value nil})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! :jsonb value)))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! [:union :jsonb :uuid] :unrelated)))))


(deftest jsonb-validation-accepts-the-runtime-values-of-its-list-subtypes
  (is (types/subtype? [:list :int] :jsonb))
  (doseq [value [[1 2] '(1 2) (map identity [1 2]) '()]]
    (is (= value (validator/validate! [:list :int] value)))
    (is (= value (validator/validate! :jsonb value)))
    (is (= [value] (validator/validate! [:list :jsonb] [value]))))
  (doseq [value [#{1 2} :unrelated (random-uuid) (Object.)]]
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! :jsonb value)))))


(deftest inferred-empty-map-types-retain-their-exact-domain
  (is (= :empty-map (validator/checked-type :empty-map)))
  (doseq [value [{} (array-map) (sorted-map)]]
    (is (= value (validator/validate! :empty-map value))))
  (doseq [value [{:extra 1} [] nil '() 0 ""]]
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! :empty-map value))))
  (is (= [{} ["value"]] (validator/validate! [:list [:union :empty-map [:list :text]]] [{} ["value"]])))
  (is (thrown? clojure.lang.ExceptionInfo
        (validator/validate! [:list [:union :empty-map [:list :text]]] [{} [7]]))))


(deftest unconstrained-list-validation-does-not-read-its-elements
  (let [never-read (lazy-seq (throw (ex-info "List was realized" {})))
        check (validator/build [:list :any])]
    (is (identical? never-read (check never-read)))
    (is (thrown? clojure.lang.ExceptionInfo (check {:not-a-list true})))))


(deftest unconstrained-map-values-remain-unread
  (let [unread (input/field-cell #(throw (ex-info "Read an unconstrained value" {})))
        check (validator/build [:map [:union :keyword :text] :any])
        attributes (input/dictionary-view {"title" unread :class unread})]
    (is (identical? attributes (check attributes)))
    (is (= {:type :execution-error/type-mismatch :errors [{:path [0 :key] :code :type-mismatch}]}
           (try (check (input/dictionary-view {9 unread}))
                (catch clojure.lang.ExceptionInfo error (ex-data error)))))))


(deftest repeated-key-validation-is-local-to-the-map-and-type
  (let [check (validator/build [:map :keyword :any])
        registry (zipmap (map #(keyword (str "f" %)) (range 20)) (repeat nil))
        invalid (assoc registry "unexpected" nil)]
    (dotimes [_ 2]
      (is (identical? registry (check registry)))
      (is (thrown? clojure.lang.ExceptionInfo (check invalid)))
      (is (thrown? clojure.lang.ExceptionInfo (validator/validate! [:map :text :any] registry))))))


(deftest unconstrained-map-validation-does-not-enumerate-keys
  (let [unread (proxy [clojure.lang.APersistentMap] []
                 (seq [] (throw (ex-info "Enumerated an unconstrained map" {}))))
        check (validator/build [:map :any :any])]
    (is (identical? unread (check unread)))
    (is (thrown? clojure.lang.ExceptionInfo (check [])))))


(deftest unconstrained-refinement-still-checks-its-base-type
  (let [check (validator/build [:refine :text [:any]])]
    (is (= "" (check "")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value does not match" (check 4)))))


(deftest declaration-aliases-and-variants-use-the-same-validator
  (types/register-type-alias! :color [:refine :text [:matches "^#[a-fA-F0-9]{6}$"]])
  (types/register-type-alias! :color-record {:color :color})
  (is (= {:color "#aabbcc"} (validator/validate! :color-record {:color "#aabbcc"})))
  (is (= {:kind :ok :value 1}
         (validator/validate! [:union {:kind [:refine :keyword [:= :ok]] :value :int}
                               {:kind [:refine :keyword [:= :error]] :message :text}]
                              {:kind :ok :value 1}))))


(deftest unsupported-declarations-fail-before-seeing-an-input
  (doseq [t [[:fn {} :int #{} #{:browser-main}] 'a :missing
             [:refine :text [:call :arbitrary-predicate]]
             [:refine :text [:matches "["]]
             {:items [:list [:refine :int [:call :unknown]]]}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot build a validator" (validator/build t)))))


(deftest errors-have-paths-without-input-values-or-dynamic-keys
  (doseq [[t value path]
          [[{:colors [:list :int]} {:colors [1 "secret-value"]} [:colors 1]]
           [{:color :text} {} [:color]]
           [[:map :text :int] {"secret-key" "secret-value"} [0 :value]]
           [[:refine :int [:>= 0]] -99 []]]]
    (let [e (try (validator/validate! t value) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= {:type :execution-error/type-mismatch
              :errors [{:path path :code (cond
                                           (= value {}) :missing-field
                                           (= value -99) :refinement-mismatch
                                           :else :type-mismatch)}]}
             (ex-data e)))
      (is (not (re-find #"secret|99" (str (ex-message e) (ex-data e))))))))


(deftest variant-declarations-and-recursive-aliases-have-explicit-outcomes
  (is (= {:tag :ok :value 3}
         (validator/validate! [:variant :ok :int :err :text] {:tag :ok :value 3})))
  (types/register-type-alias! :node {:next :node})
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot build a validator"
        (validator/build :node))))


(deftest checked-types-and-runtime-validators-share-variant-normalization
  (let [variant [:variant :ok :int :err :text]
        union (types/desugar-variant variant)]
    (types/register-type-alias! :outcome union)
    (doseq [[declaration canonical value]
            [[variant union {:tag :ok :value 3}]
             [{:result variant} {:result union} {:result {:tag :err :value "no"}}]
             [[:list variant] [:list union] [{:tag :ok :value 3}]]
             [[:map :keyword :outcome] [:map :keyword union] {:x {:tag :ok :value 3}}]]]
      (is (= canonical (validator/checked-type declaration)))
      (is (true? (types/well-formed? (validator/checked-type declaration))))
      (is (= value (validator/validate! declaration value))))))


(deftest recursive-unions-refuse-construction-before-alias-normalization
  (doseq [body [[:union :null [:list :node]]
                {:next [:list :node]}
                [:list [:map :keyword :node]]]]
    (types/register-type-alias! :node body)
    (doseq [declaration [:node [:union :node :text] {:items [:list :node]}]]
      (let [e (try (validator/build declaration) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :types/unsupported-validator (:type (ex-data e)))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot build a validator"
            (validator/checked-type declaration))))))


(deftest variant-normalization-does-not-rewrite-literal-refinement-operands
  (let [literal [:variant :ok :int :err :text]
        t [:refine [:list :any] [:= literal]]]
    (is (= t (validator/checked-type t)))
    (is (= literal (validator/validate! t literal)))))


(deftest raw-variants-visit-recursive-payloads-before-desugaring
  (types/register-type-alias! :node [:union :null [:list :node]])
  (doseq [declaration [[:variant :ok :node :err :text]
                       {:result [:variant :ok :node :err :text]}
                       [:list [:variant :ok :node :err :text]]]]
    (let [e (try (validator/build declaration) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= :types/unsupported-validator (:type (ex-data e)))))))


(deftest request-body-validation-preserves-the-stream-and-its-position
  (let [stream (ByteArrayInputStream. (byte-array [1 2 3]))
        validate-body (validator/build [:union :null :input-stream :text :jsonb])]
    (is (identical? stream (validate-body stream)))
    (is (= {:v 2} (validate-body {:v 2})))
    (is (= 3 (ByteArrayInputStream/.available stream)))
    (is (thrown? clojure.lang.ExceptionInfo (validate-body (Object.))))))


(deftest repeated-record-vector-checks-are-isolated-by-identity
  (let [check (validator/build [:list {:label [:union :text :null]}])
        rows (mapv (fn [i] {:label (str i)}) (range 100))
        invalid (assoc-in rows [99 :label] false)]
    (is (identical? rows (check rows)))
    (is (identical? rows (check rows)))
    (dotimes [_ 2]
      (is (= [99 :label]
             (try (check invalid)
                  (catch clojure.lang.ExceptionInfo e (get-in (ex-data e) [:errors 0 :path]))))))
    (is (nil? (get-in (check (assoc-in rows [0 :label] nil)) [0 :label])))))


(deftest tuple-keys-check-each-position-and-exact-length
  (let [id (random-uuid)
        shape [:map [:tuple :keyword :uuid] :keyword]
        check (validator/build shape)
        entries {[:entity id] :source}]
    (is (= shape (validator/checked-type shape)))
    (is (identical? entries (check entries)))
    (doseq [key [[id :entity] [:entity] [:entity id nil] :entity]]
      (is (thrown? clojure.lang.ExceptionInfo (check {key :source}))))
    (is (thrown? clojure.lang.ExceptionInfo (check {[:entity id] "source"})))
    (is (thrown? clojure.lang.ExceptionInfo (validator/validate! [:tuple :int] (repeat 1))))
    (is (= [] (validator/validate! [:tuple] [])))
    (is (thrown? clojure.lang.ExceptionInfo (validator/build [:tuple :fn])))))


(deftest mixed-registry-keys-preserve-all-invalid-positions
  (let [check (validator/build [:map [:union :text :keyword :uuid] :any])
        registry (array-map "a" 0 42 1 :b 2 (random-uuid) 3 false 4)]
    (is (= [{:path [1 :key] :code :type-mismatch} {:path [4 :key] :code :type-mismatch}]
           (try (check registry)
                (catch clojure.lang.ExceptionInfo error (:errors (ex-data error))))))
    (let [valid (dissoc registry 42 false)]
      (is (identical? valid (check valid))))))
