(ns graphden.packages.records.field-history
  "Published native and record field identity revisions. A slot in an older
   branch retains its original physical row. The revised declaration belongs
   to the owning branch's record or input contract."
  (:require
    [graphden.packages.records.ids :as ids]
    [graphden.types.core.shapes :as shapes]
    [graphden.types.nominal :as nominal]))


(defn- field
  [module owner field-name]
  (ids/slot-id (ids/fn-id module owner) field-name))


(def ^:private subtype-candidate (field "web.crud" :subtype? :candidate))
(def ^:private first-collection (field "core.collections" :first :coll))
(def ^:private rest-collection (field "core.collections" :rest :coll))
(def ^:private contains-collection (field "core.collections" :contains? :coll))
(def ^:private get-collection (field "core.collections" :get :coll))
(def ^:private every-predicate (field "core.hof" :every? :pred))
(def ^:private present-names (field "app.registry" :_anon-77360ac96318012a :present-names))
(def ^:private response-envelope (field "web.errors" :json-envelope-response :envelope))
(def ^:private form-body (field "web.crud" :form-decode :string))
(def ^:private resource-paths (field "core.system" :concat-resources :paths))
(def ^:private query-request (field "web.crud" :query-param :request))
(def ^:private ring-request (ids/fn-id "web.ring-adapter" :ring-request-shape))
(def ^:private stylesheet-css (field "app.page" :stylesheet-handler :css))
(def ^:private css-source (ids/fn-id "core.refinements" :css-source))
(def ^:private form-data-shape (ids/fn-id "web.crud" :_form-data-shape))


(def ^:private nullable-query-request
  {:before :ring-request-shape :before-id ring-request
   :after [:union :null :ring-request-shape] :restore-from-original? true})


(def ^:private query-request-reader
  (assoc nullable-query-request :source (field "core.collections" :get-in :map)))


(def ^:private response-headers [:union :null [:map [:union :keyword :text] :text]])
(def ^:private ring-response-headers (field "core.system" :ring-response-shape :headers))
(def ^:private response-builder-headers (field "core.system" :_ring-response--w-headers :headers))
(def ^:private text-map (ids/fn-id "core.refinements" :text-map))


(def ^:private nullable-ui-result
  {:before :keyword-map :before-id (ids/fn-id "core.refinements" :keyword-map)
   :after [:union :null [:map :keyword :any]]
   :before-required false :source (field "core.collections" :get :coll)
   :default-nil? true :restore-from-original? true})


(def ^:private form-parsers
  (let [name-reader #uuid "03fd7698-46b0-5169-b795-4fc5e20a2a53"
        function-reader #uuid "a15a1e30-5eb2-565f-8eab-dc9f4d9f8800"
        binding-reader #uuid "edddc902-9b02-5646-b5d4-2a67812fa25c"
        service-field (field "web.crud" :parse-service-from-form :form-data)]
    (into {}
          (map (fn [[owner source]]
                 [(field "web.crud" owner :form-data)
                  {:before :_form-data-shape :before-id form-data-shape :source source
                   :after [:union :null [:map :any :any] [:list :any] [:set :any]]
                   :before-required true :after-required false :default-nil? true :restore-from-original? true}]))
          {:parse-ns-from-form name-reader :parse-fn-from-form name-reader
           :parse-slot-from-form name-reader :parse-fn-slot-from-form function-reader
           :parse-binding-from-form function-reader :parse-binding-list-item-from-form binding-reader
           :parse-service-from-form function-reader :parse-service-create-from-form service-field})))


(def ^:private semver-inputs
  ;; The archived selector tests nil and equality, then stringifies the input.
  (let [spec {:before :nullable-text :before-id (ids/fn-id "core.refinements" :nullable-text)
              :after :any :restore-from-original? true}
        candidates {:before [:list :any] :before-id (ids/primitive-fn-id :sequence)
                    :after [:union :null [:list :any]] :after-required false :restore-from-original? true}
        filter-versions (field "app.registry" :_anon-9247da050c44fc74 :versions)
        check-nil (field "app.registry" :_anon-8c0e7d364095c6c6 :spec)
        equality (field "core.logic" :equal? :a)]
    {(field "app.registry" :semver-pick :spec)
     (assoc spec :source check-nil :before-required true :after-required false :declared-input? true)
     (field "app.registry" :semver-pick :versions)
     (assoc candidates :source filter-versions :before-required true :default-nil? true :declared-input? true)
     check-nil (assoc spec :source (field "core.logic" :nil? :value) :before-required false)
     (field "app.registry" :_anon-d79177f35d5eb471 :spec)
     (assoc spec :source (field "core.strings" :to-str :value) :before-required false)
     (field "app.registry" :_anon-9e620e2be119798a :spec)
     (assoc spec :source equality :before-required false)
     (field "app.registry" :_anon-2c56738567def25c :spec)
     (assoc spec :source equality :before-required false)
     (field "app.registry" :_pkgv-resolved :pkg-version)
     (assoc spec :source (field "app.registry" :semver-pick :spec) :before-required false :declared-input? true)
     (field "app.registry" :_anon-8776c103bf99015e :pkg-name)
     {:before :text :before-id (ids/primitive-fn-id :text) :after :any
      :before-required false :source (field "core.collections" :assoc :value) :restore-from-original? true}}))


(def ^:private registry-dependency-inputs
  (let [name-type [:union :text :keyword]
        list-type [:list name-type]
        list-field {:before [:list :jsonb] :before-id (ids/primitive-fn-id :sequence)
                    :after list-type :restore-from-original? true}
        reader (field "app.registry" :_anon-cddce3a4499d18ac :dependencies)]
    {(field "app.registry" :_registry-dependency-name :dependency)
     {:before :jsonb :before-id (ids/primitive-fn-id :jsonb) :after name-type}
     reader (assoc list-field :source (field "core.hof" :map :coll) :before-required false)
     (field "app.registry" :missing-package-dependencies :dependencies)
     (assoc list-field :source reader :before-required true :after [:union :null list-type]
            :after-required false :default-nil? true :declared-input? true)}))


(def ^:private field-revisions
  {subtype-candidate {:before :type-expression :before-id (ids/fn-id "core.refinements" :type-expression)
                      :after [:union :null :type-expression]}
   (field "web.crud" :closed-enum-of :expected)
   {:before :type-expression :before-id (ids/fn-id "core.refinements" :type-expression)
    :after [:union :null :type-expression]}
   (field "web.crud" :fn-type-bound-effects :expected)
   {:before :type-expression :before-id (ids/fn-id "core.refinements" :type-expression)
    :after [:union :null :type-expression]}
   first-collection {:before '[:list a] :after '[:union :null [:list a]]}
   (field "core.collections" :sort :coll)
   {:before '[:list a] :after '[:union [:list a] [:set a]]
    :descriptions ["List to sort." "List or set to sort."]}
   (field "app.common.tests" :_anon-a2bb56dac96e0ebf :route)
   {:before '[:list a] :before-id (ids/primitive-fn-id :sequence)
    :after [:union :null [:list :any]] :before-required false
    :source rest-collection :default-nil? true :restore-from-original? true}
   contains-collection
   {:before '[:union :null [:map a :any] [:list :any]]
    :after '[:union :null [:map a :any] [:list :any] [:set :any]]
    :descriptions ["Collection to test. Nil treated as empty."
                   "Collection to test for a map key, vector index, or set member. Nil is empty."]}
   get-collection
   {:before '[:union :null [:map a :any] [:list :any]]
    :after '[:union :null [:map a :any] [:list :any] [:set :any]]
    :descriptions ["Map or vector to read from. Nil treated as empty. Values typed `:any` because real-world callers (records, mixed-element lists) are heterogeneous; only the map key type `a` is parametric."
                   "Map, vector, or set to read from. Nil treated as empty. Values typed `:any` because real-world callers (records, mixed-element lists) are heterogeneous; only the map key type `a` is parametric."]}
   every-predicate
   {:before '[:fn {:item a} :any #{}]
    :after '[:union [:fn {:item a} :any #{}] [:set :any]]
    :descriptions ["Pure predicate callable." "Pure predicate or set invoked as a membership predicate."]}
   (field "core.hof" :every? :coll)
   {:before '[:list a] :after '[:union [:list a] [:set a]]}
   (field "web.crud" :_types-candidates-parsed-shape :allowed-effects)
   {:before [:union :null [:list [:union :keyword :null]]] :after [:union :null [:set [:union :keyword :null]]]}
   (field "web.reitit" :proceed :next-handler)
   {:before '[:fn {:arg a} b] :after :any :before-required false
    :source (field "core.system" :invoke :func)}
   present-names
   {:before [:list :nullable-text] :after [:set :nullable-text] :source contains-collection}
   (field "web.ring-adapter" :ring-request-shape :query-string)
   {:before :text :before-required true :after [:union :null :text]
    :published-id (ids/fn-id "core.refinements" :nullable-text)}
   ring-response-headers
   {:before :text-map :before-id text-map :after response-headers}
   response-builder-headers
   {:before :text-map :before-id text-map :after response-headers
    :source (field "core.collections" :assoc :value) :default-nil? true}
   (field "core.system" :ring-response :body)
   {:before :text :before-id (ids/primitive-fn-id :text) :after [:union :null :text]
    :source (field "core.collections" :assoc :value) :default-nil? true}
   stylesheet-css
   {:before :css-source :before-id css-source :after [:union :null :text]
    :before-required false :source (field "core.system" :ring-response :body)
    :default-nil? true :restore-from-original? true}
   (field "app.common" :route :method)
   {:before :keyword-or-text :before-id (ids/fn-id "core.refinements" :keyword-or-text)
    :after [:union :null :keyword :text] :before-required true :after-required false
    :source (field "app.common" :method-map :method) :default-nil? true}
   (field "app.common" :route-with-middleware :method)
   {:before :keyword-or-text :before-id (ids/fn-id "core.refinements" :keyword-or-text)
    :after [:union :null :keyword :text] :before-required true :after-required false
    :source (field "app.common" :method-map :method) :default-nil? true
    :restore-from-original? true}
   (field "app.common" :route-with-middleware :middleware)
   {:before [:list :any] :before-id (ids/primitive-fn-id :sequence)
    :after [:union :null [:list :any]] :before-required true :after-required false
    :source (field "app.common" :_method-map-with-middleware :middleware) :default-nil? true
    :restore-from-original? true}
   (field "web.crud" :html-error-response :status)
   {:before :int :before-id (ids/primitive-fn-id :int) :after :any
    :before-required true :after-required false :source #uuid "b417d9a1-10f9-5f16-a72a-e5205d639b64"}
   (field "web.crud" :html-error-response :reason)
   {:before :text :before-id (ids/primitive-fn-id :text) :after :any
    :before-required true :after-required false :source #uuid "c8f0439c-21ef-535c-b834-f022fb2f79c7"}
   (field "web.crud" :html-action-response :result)
   {:before :_partial-response-shape :before-id (ids/fn-id "web.crud" :_partial-response-shape)
    :after [:union :null [:map :any :any]] :before-required true :after-required false
    :source (field "web.crud" :_action-status :result)
    :declared-input? true :default-nil? true}
   #uuid "b417d9a1-10f9-5f16-a72a-e5205d639b64"
   {:before :int :before-id (ids/primitive-fn-id :int) :after :any :before-required false}
   #uuid "c8f0439c-21ef-535c-b834-f022fb2f79c7"
   {:before :text :before-id (ids/primitive-fn-id :text) :after :any :before-required false}
   (ids/slot-id #uuid "c26b7aaf-8e65-55ed-878f-fb15864d1415" :status)
   {:before :int :before-id (ids/primitive-fn-id :int) :after :any}
   (ids/slot-id #uuid "c26b7aaf-8e65-55ed-878f-fb15864d1415" :headers)
   {:before :text-map :before-id text-map :after [:map [:union :text :keyword] :text]}
   (field "web.tests" :_wt-resp-sig :resp)
   {:before [:map :any :any] :before-id (ids/primitive-fn-id :jsonb)
    :after :any :before-required true :after-required false
    :source #uuid "6b18030a-3772-579c-bdf0-33e42e3fcaa6" :default-nil? true
    :restore-from-original? true :declared-input? true}
   (field "web.crud" :json-handler :data)
   {:before :jsonb :before-id (ids/primitive-fn-id :jsonb)
    :after :jsonb :before-required true :after-required false
    :source (field "core.system" :to-json-string :data) :default-nil? true
    :restore-from-original? true}
   form-body
   {:before :nullable-text :before-id (ids/fn-id "core.refinements" :nullable-text)
    :after :nullable-text :before-required true :after-required false
    :source (field "web.crud" :_form-decode-raw :string) :default-nil? true}
   resource-paths
   {:before [:list :text] :before-id (ids/primitive-fn-id :sequence)
    :after [:list :text] :before-required true :after-required false
    :source (field "core.system" :_concat-resources-list :paths) :default-nil? true}
   query-request
   (assoc nullable-query-request :before-required true :after-required false
          :source (field "web.crud" :_query-param-string-key :request) :default-nil? true
          :declared-input? true)
   (field "web.crud" :_query-param-string-key :request) query-request-reader
   (field "web.crud" :_query-param-keyword-key :request) query-request-reader
   (field "app.ui-components" :_ui-failure-type :result) nullable-ui-result
   (field "app.ui-components" :_anon-f889aaf4a9bb89ad :result) nullable-ui-result
   (field "app.inheritance" :_inheritance-wire-field :wire-field)
   {:before :keyword :before-id (ids/primitive-fn-id :keyword)
    :after [:union :null :keyword] :before-required false
    :source (field "core.logic" :const :value) :restore-from-original? true}
   response-envelope
   {:before :nullable-keyword-map :before-id (ids/fn-id "core.refinements" :nullable-keyword-map)
    :after [:union :null :keyword-map] :before-required true :after-required false
    :source (field "web.errors" :_jer-env :envelope) :default-nil? true}})


(def ^:private revisions
  (merge field-revisions form-parsers
         (update-vals semver-inputs #(assoc % :migration-stage :registry-semver))
         (update-vals registry-dependency-inputs #(assoc % :migration-stage :registry-dependencies))))


(def ^:private nullable-collections
  (into {rest-collection {:before '[:list a] :after '[:union :null [:list a]]}}
        (map (fn [port]
               [(field "core.hof" port :coll)
                {:before '[:list a] :after (if (= :every? port)
                                             '[:union :null [:list a] [:set a]]
                                             '[:union :null [:list a]])}]))
        [:map :filter :sort-by :group-by :every?]))


(def ^:private later-revisions
  (into nullable-collections
        (map (fn [id] [id (assoc (revisions id) :after [:union :null [:map :any :any]])]))
        [ring-response-headers response-builder-headers]))


(defn alias-declaration-type
  "A newly nullable native port retains its original when-present alias type."
  [slot declared]
  (let [{:keys [before after]} (nullable-collections slot)]
    (if (and after (= declared after)) before declared)))


(defn prior-declaration-type
  "Return the published predecessor for this exact field and declaration."
  [slot declared]
  (some (fn [{:keys [before after]}] (when (and after (= declared after)) before))
        [(later-revisions slot) (revisions slot)]))


(defn vector-binding-type
  "Keep the original append semantics when the slot now also admits nil."
  [slot type]
  (or (shapes/vector-binding-type type)
      (let [{:keys [before after]} (or (nullable-collections slot) (revisions slot))]
        (when (and (= after type) (shapes/list-type? before)
                   (or (= [:union :null before] after)
                       (= before (shapes/vector-binding-type (into [:union] (remove #{:null}) (shapes/union-members after))))))
          before))))


(def tag :graphden.input/field-abi-revision-v1)


(defn revision-id
  [{:keys [id source-slot-id]}]
  (if-let [own (or (later-revisions id) (revisions id))]
    (when (= source-slot-id (:source own)) id)
    (when (#{subtype-candidate first-collection contains-collection get-collection every-predicate} source-slot-id) source-slot-id)))


(defn token
  [row]
  (when-let [type (::logical-type (meta row))]
    (let [id (revision-id row)]
      (cond-> [tag (str id)] (= type (:after (later-revisions id))) (conj 2)))))


(defn revision-token?
  [form]
  (and (vector? form) (= tag (first form))))


(defn resolve-token
  [form]
  (when (revision-token? form)
    (let [[_ text] form
          id (when (string? text) (parse-uuid text))
          revision (cond (= form [tag (str id)]) (revisions id)
                         (= form [tag (str id) 2]) (later-revisions id))]
      (when-not revision
        (throw (ex-info "Invalid field ABI revision" {:type :types/field-receipt :code :invalid-field-abi-revision})))
      (assoc revision :id id))))


(defn logical-body
  [revision]
  (if (#{ring-request (ids/fn-id "core.refinements" :type-expression)} (:before-id revision))
    [:union :null [nominal/tag (str (:before-id revision))]]
    (condp = (:id revision)
      present-names [:set [nominal/tag (str (ids/fn-id "core.refinements" :nullable-text))]]
      response-envelope [:union :null [nominal/tag (str (ids/fn-id "core.refinements" :keyword-map))]]
      form-body [:union :null :text]
      resource-paths [:union :null [:list :text]]
      (:after revision))))


(defn revision
  [row]
  (let [id (revision-id row)] (or (later-revisions id) (revisions id))))


(defn declared-field-id
  [row resolve-type]
  (let [field-revision (resolve-token (token row))]
    (if (and field-revision (= (:type-fn-id row) (resolve-type (:before field-revision))))
      (resolve-type (:after field-revision))
      (:type-fn-id row))))


(defn immutable-slot
  ([row resolve-type]
   (immutable-slot row resolve-type nil))
  ([row resolve-type declared]
   (let [id (when (= :slot (:kind row)) (revision-id row))
         matched (some #(when (and % (or (nil? declared) (= declared (:after %)))
                                   (= (:type-fn-id row) (resolve-type (:after %)))
                                   (or (not= (:before %) (:after %)) (not (contains? % :after-required))
                                       (= (:required row) (:after-required %)))) %)
                       [(later-revisions id) (revisions id)])]
     (if-let [{:keys [before after descriptions before-required after-required]} matched]
       (with-meta (cond-> (assoc row :type-fn-id (resolve-type before))
                    (and (some? before-required) (= after-required (:required row))) (assoc :required before-required)
                    (and descriptions (= (:id row) id) (= (:description row) (second descriptions))) (assoc :description (first descriptions)))
         (assoc (meta row) ::logical-type after))
       row))))
