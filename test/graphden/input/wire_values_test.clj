(ns graphden.input.wire-values-test
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is]]
    [graphden.crud.request :as request]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as bind]
    [graphden.crud.structured-run :as run]
    [graphden.executor.browser-plan :as browser-wire]
    [graphden.input.context :as context]
    [graphden.input.wire-values :as wire]
    [graphden.types.check.literals :as literals]))


(defn- typed-field
  [type]
  (let [[owner descriptor field scalar] (repeatedly 4 random-uuid)
        ctx (context/build-context
              {:fns {owner {:input-type-fn-id descriptor}}
               :members {descriptor [{:slot-id field :position 0}]}
               :fields {field {:id field :name "method" :type-fn-id scalar}}
               :type-bodies {scalar type}})]
    {:owner owner :context ctx}))


(deftest closed-scalar-http-values-keep-types-in-bind-and-run
  (let [{:keys [owner context]} (typed-field [:union :keyword :null :text])
        graph (structured/analyze context owner)
        surface (:public-input graph)
        paths (wire/argument-formats surface)
        binding-id (random-uuid)]
    (is (= {[:method] :keyword} paths))
    (is (= [:text :keyword :null]
           (get-in (structured/project-analysis graph true) [:fields 0 :scalar-input-modes])))
    (doseq [expected ["false" "" "null" ":delete" :delete :http/delete nil]]
      (let [literal (wire/encode-literal expected)
            send-request (fn [body] (request/read-json-body {:body (json/generate-string body)}))
            args (:args (send-request {:args {:method literal :other ["keyword" nil "ordinary"]}}))
            command (assoc (send-request {:value literal}) :fn-id owner :path [:method])
            saved (bind/checked-row {} context command binding-id)]
        (is (:value-present saved))
        (is (= expected (:value saved) (:method (wire/decode-arguments paths args))))
        (is (= ["keyword" nil "ordinary"] (:other (wire/decode-arguments paths args))))))
    (is (= {} (wire/decode-arguments paths {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured keyword"
          (wire/decode-arguments paths {:method ["keyword" nil ""]})))))


(deftest tagged-shaped-json-array-stays-data-in-a-container-union
  (let [type [:union :keyword {:label :text} [:map :keyword :any] [:list :any]]
        surface {:routes {[:argument] {:kind :input-field :type type}}}
        body (request/read-json-body {:body "{\"argument\":[\"keyword\",null,\"delete\"]}"})]
    (is (nil? (wire/scalar-modes type)))
    (is (= ["keyword" nil "delete"] (wire/decode-literal (wire/scalar-modes type) (:argument body))))
    (is (= body (wire/decode-arguments (wire/argument-formats surface) body)))))


(deftest editable-compound-literals-preserve-key-kinds-and-tag-shaped-vectors
  (let [value {:status :delete
               :headers {"Content-Type" "application/json"}
               :items [["keyword" nil "ordinary"] nil ":delete"]}
        {:keys [edit-value edit-value-format]} (wire/edit-literal nil value)
        received (request/read-json-body {:body (json/generate-string {:value edit-value})})]
    (is (= "tagged" edit-value-format))
    (is (= value (wire/decode-typed-literal (:value received))))
    (is (= {:edit-value "false"} (wire/edit-literal nil "false")))
    (is (= {:edit-value nil} (wire/edit-literal nil nil)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured literal"
          (wire/decode-typed-literal ["map" [["status" ["keyword" nil ""]]]])))))


(deftest only-map-and-null-paths-decode-tagged-run-maps
  (let [value {:method :post :header ":post" :data {"key" [["nil"] ["map" []]]}}
        encoded (:edit-value (wire/edit-literal nil value))
        map-type [:union :null {:method :keyword :header :text :data [:map :text :any]}]
        list-type [:union :null [:map :text :any] [:list :any]]
        surface {:routes {[:options :record] {:kind :input-field :type map-type}
                          [:untyped] {:kind :input-field :type :any}
                          [:collection] {:kind :input-field :type list-type}}}
        formats (wire/argument-formats surface)
        args {:options {:record encoded} :untyped encoded :collection encoded}]
    (is (= {[:options :record] :map} formats))
    (is (= (assoc-in args [:options :record] value) (wire/decode-arguments formats args)))
    (is (= {:options {:record nil}} (wire/decode-arguments formats {:options {:record ["nil"]}})))
    (is (= {:options {:record {:method "GET"}}}
           (wire/decode-arguments formats {:options {:record {:method "GET"}}})))
    (is (= {} (wire/decode-arguments formats {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured literal"
          (wire/decode-arguments formats {:options {:record ["map" "not-entries"]}})))))


(deftest tagged-edits-preserve-sets-uuids-and-non-string-map-keys
  (let [id (random-uuid)
        input {17 #{nil false id :name (float 0.3)} id ["set" [1.25]]}
        encoded (:edit-value (wire/edit-literal nil input))
        json-body (request/read-json-body {:body (json/generate-string {:value encoded})})]
    (is (= input (wire/decode-typed-literal (:value json-body))))
    (is (= :map (first (literals/classify-input-literal input))))
    (is (= [:set :keyword] (literals/classify-input-literal #{:name})))
    (is (= #{:name} (wire/decode-typed-literal (:edit-value (wire/edit-literal nil #{:name})))))
    (is (= id (wire/decode-typed-literal (:edit-value (wire/edit-literal nil id)))))
    (is (= {:edit-value 1.25} (wire/edit-literal nil 1.25)))
    (is (thrown? clojure.lang.ExceptionInfo (browser-wire/decode-value encoded)))
    (is (thrown? clojure.lang.ExceptionInfo (browser-wire/encode-value input)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured literal"
          (wire/decode-typed-literal ["set" [["nil"] ["nil"]]])))))


(deftest typed-run-values-decode-only-on-unambiguous-paths
  (let [id (random-uuid)
        field (fn [type] {:kind :input-field :type type})
        formats (wire/argument-formats
                  {:routes {[:options :id] (field [:union :uuid :null])
                            [:tags] (field [:set :keyword])
                            [:raw] (field [:union :uuid [:list :text]])
                            [:mixed] (field [:union [:set :keyword] :uuid])
                            [:other] (field :any)}})
        identifier ["uuid" (str id)]
        tags ["set" [["keyword" nil "selected"]]]
        args {:options {:id identifier} :tags tags :raw identifier :mixed identifier :other tags}]
    (is (= {[:options :id] :uuid [:tags] :set} formats))
    (is (= (assoc args :options {:id id} :tags #{:selected}) (wire/decode-arguments formats args)))
    (is (= {:options {:id nil} :tags #{}} (wire/decode-arguments formats {:options {:id nil} :tags ["set" []]})))
    (is (= {} (wire/decode-arguments formats {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured literal"
          (wire/decode-arguments formats {:options {:id ["uuid" "bad"]}})))))


(deftest closed-inputs-use-the-same-literals-in-the-editor-and-jvm-run
  (doseq [[type kind expected] [[:uuid "uuid" (random-uuid)]
                                [[:union :null :uuid] "uuid" (random-uuid)]
                                [[:set :keyword] "set" #{:get :post}]]]
    (let [{:keys [owner context]} (typed-field type)
          graph (structured/analyze context owner)
          formats (wire/argument-formats (:public-input graph))
          encoded (:edit-value (wire/edit-literal nil expected))
          received (request/read-json-body {:body (json/generate-string {:value encoded})})
          command (assoc received :fn-id owner :path [:method] :value-format "tagged")
          row (bind/checked-row {} context command (random-uuid))]
      (is (= kind (get-in (structured/project-analysis graph true) [:fields 0 :tagged-input-kind])))
      (is (= expected (:value row) (:method (wire/decode-arguments formats {:method (:value received)}))))
      (#'run/check-input-contract! {:method type})))
  (doseq [type [[:set :any] [:set [:set :text]] [:union [:set :text] [:list :text]]]]
    (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! {:method type})))))


(deftest sequence-inputs-accept-the-same-list-envelope-as-untyped-lists
  (doseq [type [:sequence [:union :null :sequence] [:list :any]]]
    (let [formats (wire/argument-formats {:routes {[:items] {:kind :input-field :type type}}})
          items ["text" false 3]
          tagged {:tagged-list (:edit-value (wire/edit-literal nil items))}]
      (is (= :list (wire/tagged-input-kind type)))
      (is (= {:items items} (wire/decode-arguments formats {:items tagged})))
      (is (= {:items items} (wire/decode-arguments formats {:items items})))))
  (is (nil? (wire/tagged-input-kind [:union :sequence [:map :keyword :any]]))))


(deftest list-run-distinguishes-explicit-typed-elements-from-ordinary-json-arrays
  (let [type [:union :null [:list :keyword]]
        {:keys [owner context]} (typed-field type)
        graph (structured/analyze context owner)
        formats (wire/argument-formats (:public-input graph))
        expected [:get :api/post]
        encoded (:edit-value (wire/edit-literal nil expected))
        envelope {:tagged-list encoded}
        received (request/read-json-body {:body (json/generate-string {:method envelope})})]
    (is (= "list" (get-in (structured/project-analysis graph true) [:fields 0 :tagged-input-kind])))
    (is (= {:method expected} (wire/decode-arguments formats received)))
    (#'run/check-input-contract! {:method type})
    (doseq [raw [nil [] encoded ["nil"] (assoc envelope :extra true)]]
      (is (= {:method raw} (wire/decode-arguments formats {:method raw}))))
    (doseq [t [:any [:union [:list :keyword] [:map :keyword :any]]]]
      (let [surface {:routes {[:method] {:kind :input-field :type t}}}]
        (is (= received (wire/decode-arguments (wire/argument-formats surface) received)))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid structured list"
          (wire/decode-arguments formats {:method {:tagged-list ["nil"]}})))))


(deftest typed-record-lists-retain-fractions-with-uuid-fields
  (let [id (random-uuid)
        type [:list {:id :uuid :ratio :float}]
        formats (wire/argument-formats {:routes {[:rows] {:kind :input-field :type type}}})
        record [["map" [[["keyword" nil "id"] ["uuid" (str id)]] [["keyword" nil "ratio"] ["float" "-0.125"]]]]]
        body {:rows {:tagged-list ["vector" record]}}
        decoded (wire/decode-arguments formats (request/read-json-body {:body (json/generate-string body)}))]
    (#'run/check-input-contract! {:rows type})
    (is (= {:rows [{:id id :ratio -0.125}]} decoded))
    (is (double? (get-in decoded [:rows 0 :ratio])))
    (is (= (:rows decoded) (wire/decode-typed-literal (:edit-value (wire/edit-literal nil (:rows decoded))))))))


(deftest json-arguments-remain-plain-bounded-data
  (let [formats (wire/argument-formats {:routes {[:options :payload] {:kind :input-field :type :jsonb}
                                                 [:options] {:kind :input-field :type {:payload :jsonb}}}})
        decode #(wire/decode-arguments formats {:options {:payload %}})]
    (#'run/check-input-contract! {:options {:payload :jsonb}})
    (is (thrown? clojure.lang.ExceptionInfo (#'run/check-input-contract! {:payload :jsonb :other :any})))
    (let [opaque (wire/argument-formats {:root {:type {:options {:payload :jsonb}}}})]
      (is (thrown? clojure.lang.ExceptionInfo
            (wire/decode-arguments opaque {:options {:payload (random-uuid)}}))))
    (is (= :jsonb (get formats [:options :payload])))
    (doseq [v [nil false "text" 42 1.25 ["keyword" nil "data"] {:ref "data" :nested [1 true]}]]
      (is (= v (get-in (decode v) [:options :payload]))))
    (doseq [v [[:not-json] (random-uuid) #{1} ##Inf {1 true} {:key 1 "key" 2} (nth (iterate vector nil) 200)]]
      (is (thrown? clojure.lang.ExceptionInfo (decode v))))
    (is (thrown? clojure.lang.ExceptionInfo
          (wire/decode-arguments formats {:options (browser-wire/encode-input-value {:payload (random-uuid)})})))))


(deftest unconstrained-run-fields-accept-only-bounded-json
  (let [field {:kind :input-field :type :any :required false}
        formats (wire/argument-formats {:root {:type {:attrs :any :nested {:label :any}}}
                                        :routes {[:attrs] field [:nested :label] field}})
        args {:attrs {:class "primary"} :nested {:label "Save"}}]
    (is (= {[:attrs] :jsonb [:nested :label] :jsonb} formats))
    (is (= args (wire/decode-arguments formats args)))
    (is (= {} (wire/decode-arguments formats {})))
    (doseq [invalid [(Object.) identity #{1} {:a 1 "a" 2}]]
      (is (thrown? clojure.lang.ExceptionInfo (wire/decode-arguments formats {:attrs invalid}))))))


(deftest optional-identity-fields-never-admit-request-ids
  (let [field {:kind :input-field :name :target :type :fn-ref :required false}
        surface {:root {:type {:target :fn-ref} :fields [field]} :routes {[:target] field}}
        projected (#'run/run-surface surface)]
    (is (= {} (wire/argument-type projected)))
    (is (empty? (get-in projected [:root :fields])))
    (is (empty? (:routes projected)))
    (doseq [unsafe [(assoc-in surface [:routes [:target] :required] true)
                    (assoc surface :routes {})
                    (assoc-in surface [:routes [:target] :type] :any)]]
      (is (= unsafe (#'run/run-surface unsafe))))))


(deftest optional-untyped-lists-are-bounded-before-execution
  (doseq [type [:sequence [:list :any]]]
    (let [field {:kind :input-field :type type :required false}
          surface {:root {:type {:items type}} :routes {[:items] field}}
          formats (wire/argument-formats surface)
          args {:items ["one" 2]}]
      (is (= {[:items] :jsonb} formats))
      (is (= args (wire/decode-arguments formats args)))
      (is (thrown? clojure.lang.ExceptionInfo (wire/decode-arguments formats {:items [(Object.)]})))
      (is (= {:items type} (wire/argument-type (assoc-in surface [:routes [:items] :required] true)))))))
