(ns graphden.storage.postgres.codec-test
  "Unit tests for PostgreSQL value codec."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.schema.graph.schema :as schema]
    [graphden.schema.input.schema :as input-schema]
    [graphden.storage.postgres.codec :as codec]
    [graphden.storage.postgres.core :as postgres]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.nominal :as nominal])
  (:import
    (org.postgresql.util
      PGobject)))


;; === Helper to create PGobject ===

(defn- make-pgobject
  "Creates a PGobject with given type and value."
  [pg-type pg-value]
  (doto (PGobject.)
    (PGobject/.setType pg-type)
    (PGobject/.setValue pg-value)))


;; === Codec instance for testing ===

(def ^:private test-codec (codec/create-codec))


(deftest value-type-variables-survive-only-the-constraint-column-codec
  (let [field (get schema/fn-fields :constraint)
        shape '[:fn {:item a :other [:map :keyword b]} [:set a] :any [:execution-var E]]
        encoded (sp/encode-value test-codec shape field)
        decoded (sp/decode-value test-codec encoded field)
        row (sp/decode-row test-codec (sp/encode-row test-codec {:constraint shape} schema/fn-fields) schema/fn-fields)]
    (is (= shape decoded (:constraint row)))
    (is (str/includes? (PGobject/.getValue encoded) "value-variable"))
    (is (= shape (nominal/decode-variables (sp/decode-value test-codec encoded nil))))
    (is (= ["a" [nominal/variable-tag "a"]]
           (sp/decode-value test-codec
                            (sp/encode-value test-codec ['a [nominal/variable-tag "a"]] {:type :jsonb})
                            {:type :jsonb})))))


(deftest variable-carriers-respect-literal-type-payloads
  (let [field (get schema/fn-fields :constraint)
        literal [nominal/variable-tag "a"]
        shape [:fn {:arg [:refine :text [:in #{literal "a"}]]} :text #{} :unknown]]
    (is (= shape (sp/decode-value test-codec (sp/encode-value test-codec shape field) field)))
    (is (= :invalid-stored-type-variable
           (try (sp/encode-value test-codec [:fn {:arg [nominal/variable-tag 42]} :any] field)
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


;; === encode-value Tests ===

(deftest encode-value-jsonb-test
  (testing "encodes map as JSONB PGobject"
    (let [result (sp/encode-value test-codec {:key "value"} {:type :jsonb})]
      (is (instance? PGobject result))
      (is (= "jsonb" (PGobject/.getType result)))
      (is (= "{\"key\":\"value\"}" (PGobject/.getValue result)))))

  (testing "encodes vector as JSONB PGobject"
    (let [result (sp/encode-value test-codec [1 2 3] {:type :jsonb})]
      (is (instance? PGobject result))
      (is (= "[1,2,3]" (PGobject/.getValue result)))))

  (testing "returns nil unchanged"
    (is (nil? (sp/encode-value test-codec nil {:type :jsonb}))))

  (testing "returns already-wrapped PGobject unchanged"
    (let [pg (make-pgobject "jsonb" "{\"existing\": true}")
          result (sp/encode-value test-codec pg {:type :jsonb})]
      (is (identical? pg result)))))


(deftest encode-value-union-test
  (testing "encodes union type as JSONB"
    (let [result (sp/encode-value test-codec {:type :ref :value "123"} {:type :union})]
      (is (instance? PGobject result))
      (is (= "jsonb" (PGobject/.getType result))))))


(deftest encode-value-enum-test
  (testing "encodes keyword as enum PGobject"
    (let [result (sp/encode-value test-codec :active {:type :enum :enum-name :user-status})]
      (is (instance? PGobject result))
      (is (= "user_status" (PGobject/.getType result)))
      (is (= "active" (PGobject/.getValue result)))))

  (testing "converts kebab-case to snake_case"
    (let [result (sp/encode-value test-codec :in-progress {:type :enum :enum-name :task-status})]
      (is (= "in_progress" (PGobject/.getValue result)))))

  (testing "returns nil unchanged"
    (is (nil? (sp/encode-value test-codec nil {:type :enum :enum-name :status}))))

  (testing "non-keyword enum value passes through unchanged"
    (is (= "already-string" (sp/encode-value test-codec "already-string" {:type :enum :enum-name :status})))))


(deftest encode-value-passthrough-test
  (testing "passes through non-special types"
    (is (= "text" (sp/encode-value test-codec "text" {:type :text})))
    (is (= 42 (sp/encode-value test-codec 42 {:type :int})))
    (is (true? (sp/encode-value test-codec true {:type :bool})))))


;; === decode-value Tests ===

(deftest decode-value-jsonb-test
  (testing "decodes JSONB PGobject to map"
    (let [pg (make-pgobject "jsonb" "{\"key\": \"value\", \"num\": 42}")
          result (sp/decode-value test-codec pg {:type :jsonb})]
      (is (= {:key "value" :num 42} result))))

  (testing "decodes JSONB array"
    (let [pg (make-pgobject "jsonb" "[1, 2, 3]")
          result (sp/decode-value test-codec pg nil)]
      (is (= [1 2 3] result))))

  (testing "decodes JSONB null"
    (let [pg (make-pgobject "jsonb" "null")
          result (sp/decode-value test-codec pg nil)]
      (is (nil? result))))

  (testing "decodes nested JSONB"
    (let [pg (make-pgobject "jsonb" "{\"nested\": {\"deep\": true}}")
          result (sp/decode-value test-codec pg nil)]
      (is (= {:nested {:deep true}} result)))))


(deftest decode-value-enum-test
  (testing "decodes enum PGobject to keyword"
    (let [pg (make-pgobject "user_status" "active")
          result (sp/decode-value test-codec pg nil)]
      (is (= :active result))))

  (testing "converts snake_case to kebab-case"
    (let [pg (make-pgobject "task_status" "in_progress")
          result (sp/decode-value test-codec pg nil)]
      (is (= :in-progress result)))))


(deftest decode-value-passthrough-test
  (testing "passes through non-PGobject values"
    (is (= "string" (sp/decode-value test-codec "string" nil)))
    (is (= 42 (sp/decode-value test-codec 42 nil)))
    (is (nil? (sp/decode-value test-codec nil nil)))
    (is (= [1 2 3] (sp/decode-value test-codec [1 2 3] nil)))))


(deftest decode-value-invalid-jsonb-test
  (testing "throws parse error for invalid JSONB"
    (let [pg (make-pgobject "jsonb" "not valid json")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Failed to parse JSONB value"
            (sp/decode-value test-codec pg nil)))))

  (testing "includes context in error for invalid JSONB"
    (let [pg (make-pgobject "jsonb" "{invalid")]
      (try
        (sp/decode-value test-codec pg nil)
        (is false "should have thrown")
        (catch clojure.lang.ExceptionInfo e
          (let [data (ex-data e)]
            (is (= :parse-error/jsonb (:type data)))
            (is (some? (:raw-value data)))
            (is (some? (:cause data))))))))

  (testing "truncates long values in error message"
    (let [long-value (str/join (repeat 200 "x"))
          pg (make-pgobject "jsonb" long-value)]
      (try
        (sp/decode-value test-codec pg nil)
        (is false "should have thrown")
        (catch clojure.lang.ExceptionInfo e
          (let [raw-value (:raw-value (ex-data e))]
            (is (str/ends-with? raw-value "...") "should be truncated")
            (is (<= (count raw-value) 104))))))))


;; === encode-row / decode-row Tests ===

(deftest encode-row-test
  (testing "converts kebab-case keys to snake_case"
    (let [result (codec/encode-row {:user-name "john"} nil)]
      (is (= {:user_name "john"} result))))

  (testing "encodes JSONB fields"
    (let [fields {:data {:type :jsonb}}
          result (codec/encode-row {:data {:a 1} :name "test"} fields)]
      (is (= "test" (:name result)))
      (is (instance? PGobject (:data result)))))

  (testing "encodes enum fields"
    (let [fields {:status {:type :enum :enum-name :user-status}}
          result (codec/encode-row {:status :active} fields)]
      (is (instance? PGobject (:status result)))
      (is (= "user_status" (PGobject/.getType (:status result))))))

  (testing "uses fallback for :value column"
    (let [result (codec/encode-row {:value {:any "data"}} nil)]
      (is (instance? PGobject (:value result)))
      (is (= "jsonb" (PGobject/.getType (:value result)))))))


(deftest decode-row-test
  (testing "converts snake_case keys to kebab-case"
    (let [result (codec/decode-row {:user_name "john"} nil)]
      (is (= {:user-name "john"} result))))

  (testing "decodes PGobject values"
    (let [pg (make-pgobject "jsonb" "{\"a\": 1}")
          result (codec/decode-row {:data pg :name "test"} nil)]
      (is (= {:a 1} (:data result)))
      (is (= "test" (:name result))))))


;; === Round-trip Tests ===

(deftest roundtrip-test
  (testing "encode then decode returns original data"
    (let [fields {:config {:type :jsonb}
                  :status {:type :enum :enum-name :user-status}
                  :name {:type :text}}
          original {:config {:nested {:data [1 2 3]}}
                    :status :active
                    :name "test"}
          encoded (codec/encode-row original fields)
          decoded (codec/decode-row encoded fields)]
      (is (= original decoded)))))


(defn- jsonb-roundtrip
  "Round-trip `v` through the codec — encode as JSONB, then decode."
  [v]
  (sp/decode-value test-codec
                   (sp/encode-value test-codec v {:type :jsonb})
                   {:type :jsonb}))


(deftest jsonb-keyword-roundtrip-test
  (testing "keyword VALUES survive jsonb round-trip"
    (is (= {:reason :no-fn} (jsonb-roundtrip {:reason :no-fn})))
    (is (= {:status :rejected :code :timeout-out-of-range}
           (jsonb-roundtrip {:status :rejected :code :timeout-out-of-range}))))

  (testing "nested keyword values in vectors round-trip"
    (is (= {:parents [:secret-leaf]} (jsonb-roundtrip {:parents [:secret-leaf]})))
    (is (= [:a :b :c] (jsonb-roundtrip [:a :b :c]))))

  (testing "nested keyword values in maps round-trip"
    (is (= {:outer {:inner :leaf}}
           (jsonb-roundtrip {:outer {:inner :leaf}})))))


(deftest jsonb-set-roundtrip-test
  (testing "Clojure sets round-trip via :_set tag"
    (is (= #{:db :io} (jsonb-roundtrip #{:db :io})))
    (is (= #{1 2 3} (jsonb-roundtrip #{1 2 3}))))

  (testing "sets nested inside maps round-trip"
    (is (= {:effects #{:db :io}}
           (jsonb-roundtrip {:effects #{:db :io}})))))


(deftest jsonb-tag-key-collision-roundtrip-test
  ;; Regression: user data that is a 1-key `:_kw` / `:_set` map whose
  ;; value is NOT the shape the carrier emits (a string for `:_kw`, a
  ;; sequence for `:_set`) used to collide with the tagged-carrier
  ;; convention and decode to nil (silent data loss) or the wrong type.
  ;; The value-type guard keeps such user maps intact.
  (testing "`:_kw` map with a non-string value stays a map (was nil)"
    (is (= {:_kw {:a 1}}  (jsonb-roundtrip {:_kw {:a 1}})))
    (is (= {:_kw :nested} (jsonb-roundtrip {:_kw :nested})))
    (is (= {:_kw [1 2]}   (jsonb-roundtrip {:_kw [1 2]}))))

  (testing "`:_set` map with a non-sequential value stays a map"
    (is (= {:_set "not-a-seq"} (jsonb-roundtrip {:_set "not-a-seq"})))
    (is (= {:_set 42}          (jsonb-roundtrip {:_set 42})))))


(deftest jsonb-string-with-colon-prefix-roundtrip-test
  ;; Regression: under the previous codec scheme, a string literal
  ;; starting with `:` (length ≥ 2) was misread as a keyword and lost
  ;; its leading colon on the round-trip. The tagged-map scheme makes
  ;; keyword carriers unambiguous; user strings are preserved as-is.
  (testing "string starting with `:` stays a string"
    (is (= ":foo" (jsonb-roundtrip ":foo")))
    (is (= ":timeout-ms must be in [1, 60000]"
           (jsonb-roundtrip ":timeout-ms must be in [1, 60000]"))))

  (testing "colon-prefixed strings inside collections stay strings"
    (is (= [":a" ":b"] (jsonb-roundtrip [":a" ":b"])))
    (is (= {:msg ":this is a string, not a keyword"}
           (jsonb-roundtrip {:msg ":this is a string, not a keyword"}))))

  (testing "single `:` character stays a string"
    (is (= ":" (jsonb-roundtrip ":")))))


(deftest jsonb-mixed-keyword-and-string-test
  ;; The whole point of the scheme: a payload can contain both keyword
  ;; values and strings-that-look-like-keywords, side by side, without
  ;; confusion.
  (testing "keyword value and colon-prefixed string coexist"
    (let [original {:reason :no-fn
                    :error ":fn-id or :fn-name required"}]
      (is (= original (jsonb-roundtrip original))))))


;; === encode-value fallback tests ===

(deftest encode-value-fallback-test
  (testing "auto-detects map as jsonb when no field-spec"
    (let [result (codec/encode-value {:key "value"} nil)]
      (is (instance? PGobject result))
      (is (= "jsonb" (PGobject/.getType result)))))

  (testing "auto-detects Instant as timestamptz when no field-spec"
    (let [now (java.time.Instant/now)
          result (codec/encode-value now nil)]
      (is (instance? java.sql.Timestamp result))))

  (testing "returns primitive unchanged when no field-spec"
    (is (= 42 (codec/encode-value 42 nil)))
    (is (= "hello" (codec/encode-value "hello" nil)))))


(deftest canonical-callable-execution-vars-survive-jsonb
  (doseq [execution [:unknown #{} #{:jvm-server :browser-main}
                     [:execution-var 'E] [:execution-var 'E-17]
                     [:execution-var 'scope/E] [:execution-var (symbol "")]]]
    (let [inner [:fn {} :int #{:db} execution]
          shape [:fn {:callback inner} [:list [:map :text inner]] #{} execution]
          encoded (sp/encode-value test-codec shape {:type :jsonb})
          decoded (sp/decode-value test-codec encoded {:type :jsonb})]
      (is (= shape decoded))
      (is (shapes/fn-type? decoded)))))


(deftest jsonb-execution-var-carrier-does-not-reinterpret-strings
  (let [literal {:name "E" :tuple ["E" [:execution-var "E"]] :var [:execution-var "E"]
                 :callback [:fn {:label "E"} "E" #{:db} [:execution-var 'E]]
                 :legacy [:fn {} [:execution-var "E"] #{}]
                 :callable-shaped-literal [:fn {} :int #{} [:execution-var "E"]]}
        decoded (sp/decode-value test-codec
                                 (sp/encode-value test-codec literal {:type :jsonb})
                                 {:type :jsonb})]
    (is (= literal decoded)))
  ;; Only the dedicated carrier restores a symbol; untagged execution
  ;; names in ordinary JSON remain strings, even in callable-shaped data.
  (let [pg (make-pgobject "jsonb" "{\"_execution_var\":\"E\"}")]
    (is (= [:execution-var 'E]
           (sp/decode-value test-codec pg {:type :jsonb}))))
  (let [pg (make-pgobject "jsonb" "[{\"_kw\":\"execution-var\"},\"E\"]")]
    (is (= [:execution-var "E"]
           (sp/decode-value test-codec pg {:type :jsonb})))))


(deftest jsonb-execution-carriers-do-not-collide-with-literal-maps
  (doseq [literal [{:_execution_var "E"}
                   {:data {:_execution_var "E"}}
                   {:_execution_escape {:_execution_var "E"}}
                   {:_execution_escape {:_execution_escape {:_execution_var "E"}}}
                   {:_execution_escape "E"}
                   {:_execution_escape nil}
                   {:_execution_var {:nested [:execution-var 'E]}}
                   {:data [{:_execution_var "E"} {:_execution_escape {:label :red}}]
                    :symbol [:execution-var 'E]
                    :tuple ["E" [:execution-var "E"]]}]]
    (is (= literal (jsonb-roundtrip literal)))))


(deftest mixed-json-key-execution-sentinels-retain-map-structure
  (doseq [literal [{:_execution_var "E" "_execution_var" "F"}
                   {:_execution_escape {:value "red"} "_execution_escape" {:value "blue"}}]]
    ;; JSON itself collapses keyword/string spellings of the same key.
    ;; Match that existing loss while preserving the resulting map shape.
    (let [json-normalized (json/parse-string (json/generate-string literal) true)
          decoded (jsonb-roundtrip literal)]
      (is (map? decoded))
      (is (= json-normalized decoded)))))


(deftest jsonb-execution-sentinel-check-accepts-sorted-maps
  (let [callable [:fn {} :int #{} [:execution-var 'E]]]
    (doseq [[literal expected]
            [[(sorted-map) {}]
             [(sorted-map :alpha :red :beta :blue) {:alpha :red :beta :blue}]
             [(sorted-map "alpha" "red" "beta" "blue") {:alpha "red" :beta "blue"}]
             [{:entries (sorted-map :initial "i" :update "u" :view "v")}
              {:entries {:initial "i" :update "u" :view "v"}}]
             [(sorted-map :_execution_var "E") {:_execution_var "E"}]
             [(sorted-map "_execution_var" "E") {:_execution_var "E"}]
             [(sorted-map :_execution_escape (sorted-map :_execution_var "E"))
              {:_execution_escape {:_execution_var "E"}}]
             [(sorted-map "_execution_escape" (sorted-map "_execution_var" "E"))
              {:_execution_escape {:_execution_var "E"}}]
             [{:data (sorted-map :callback callable :literal ["E" [:execution-var "E"]])}
              {:data {:callback callable :literal ["E" [:execution-var "E"]]}}]
             [(sorted-map-by #(compare %2 %1) :z :blue :a :red) {:z :blue :a :red}]]]
      (is (= expected (jsonb-roundtrip literal))))))


(deftest structured-input-literals-preserve-map-keys-and-legacy-values
  (let [field (:value input-schema/binding-fields)
        version-field (assoc field :uuid (get-in input-schema/mirror-config [:uuids :value]))
        uuid (random-uuid)
        value {:headers {"content-type" "application/json" :content-type "different"}
               :items [{uuid uuid "id" false} {:_kw "user data"}
                       {"_execution_escape" ["graphden.input/map/1" []]}]}
        legacy {:_execution_escape ["graphden.input/map/1" []]}
        legacy-field {:type :jsonb}
        metadata (#'postgres/build-entity-fields-index
                  {:fields {:binding-value {:entity :input-binding :field :value :type :jsonb}
                            :version-value {:entity :input-binding-version :field :value :type :jsonb}}})
        roundtrip (fn [value spec]
                    (sp/decode-value test-codec (sp/encode-value test-codec value spec) spec))]
    (doseq [spec [field version-field (get-in metadata [:input-binding :value]) (get-in metadata [:input-binding-version :value])]]
      (is (= value (roundtrip value spec)))
      (is (= legacy (sp/decode-value test-codec (sp/encode-value test-codec legacy legacy-field) spec)))
      (is (= {:headers {:content-type "application/json"}}
             (sp/decode-value test-codec
                              (sp/encode-value test-codec {:headers {"content-type" "application/json"}} legacy-field)
                              spec))))))


(deftest structured-input-preserves-source-literals-in-current-and-history-tables
  (let [tables [:input-binding :input-binding-version]
        fields (into {} (map #(vector % {:entity % :field :value :type :jsonb})) (conj tables :unrelated))
        index (#'postgres/build-entity-fields-index {:fields fields})
        literal {"Content-Type" "text/plain" :id (random-uuid)}
        roundtrip (fn [metadata table]
                    (let [field (get-in metadata [table :value])]
                      (sp/decode-value test-codec (sp/encode-value test-codec literal field) field)))]
    (doseq [table tables]
      (is (= literal (roundtrip index table))))
    (is (= {:Content-Type "text/plain" :id (str (:id literal))} (roundtrip index :unrelated)))))


(deftest result-columns-are-local-to-each-query
  (let [id (random-uuid)
        row {:id id :fn_id id :value_present false :ref_fn_id nil
             :target_path (make-pgobject "jsonb" "[]") :expression_kind "value"}
        other {"fn_id" id :public_name "name" :value_present true}
        fields input-schema/binding-fields]
    (doseq [batch [[] [row] [row row] [row other nil {}] [other row]]]
      (is (= (mapv #(codec/row->entity % fields) batch) (codec/rows->entities batch fields))))
    (let [values [{:some_column "fn_ref"} {:some_column "fn_ref"}]]
      (doseq [type [:enum :text]]
        (let [schema {:some-column {:type type}}]
          (is (= (mapv #(codec/row->entity % schema) values) (codec/rows->entities values schema))))))))
