(ns graphden.input.source-rich-types-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.persisted-type :as persisted]
    [graphden.input.source :as source]
    [graphden.input.source-named-types :as named]
    [graphden.input.source-rich-types :as rich]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]))


(deftest callable-field-requires-the-exact-anonymous-row
  (let [type [:fn {:item 'a} 'b]
        [row] (records/inline-fn-type-rows-from-form type)
        id (:id row)
        stale (assoc row :constraint [:fn {:item :text} :int])]
    (is (rich/callable-field? {id [row row]} id type))
    (is (not (rich/callable-field? {} id type)))
    (is (not (rich/callable-field? {id [row stale]} id type)))
    (is (not (rich/callable-field? {id [row]} id (types/resolve-alias type))))
    (is (not (rich/callable-field? {id [row]} (ids/primitive-fn-id :fn) type)))))


(deftest unsupported-callback-value-type-still-needs-verified-evidence
  (let [type [:fn {:item :unverified-typedef} 'b]
        [row] (records/inline-fn-type-rows-from-form type)]
    (is (not (rich/callable-field? {(:id row) [row]} (:id row) type)))))


(deftest callback-with-a-callable-argument-requires-both-physical-type-rows
  (let [type [:fn {:input :any :self [:fn {:arg :any} :any]} :any]
        [outer inner :as rows] (records/inline-fn-type-rows-from-form type)
        stored (group-by :id rows)]
    (is (rich/callable-field? stored (:id outer) type))
    (is (not (rich/callable-field? (dissoc stored (:id inner)) (:id outer) type)))
    (is (not (rich/callable-field? (assoc-in stored [(:id inner) 0 :constraint] [:fn {:wrong :any} :any])
                                   (:id outer) type)))))


(deftest collection-return-shape-must-match-the-physical-return-fk
  (is (rich/erased-return? (ids/primitive-fn-id :sequence) [:list 'b]))
  (is (rich/erased-return? (ids/primitive-fn-id :jsonb) [:map 'k 'v]))
  (is (rich/erased-return? (ids/primitive-fn-id :any) [:union [:map 'a :any] [:list :any]]))
  (is (not (rich/erased-return? (ids/primitive-fn-id :jsonb) [:union [:map 'a :any] [:list :any]])))
  (is (not (rich/erased-return? (ids/primitive-fn-id :text) [:list 'b])))
  (is (not (rich/erased-return? (ids/primitive-fn-id :sequence) [:list :unverified-typedef]))))


(deftest scalar-return-evidence-does-not-invent-a-generic-or-bottom-storage-kind
  (is (rich/erased-return? (ids/primitive-fn-id :any) 'a))
  (is (rich/erased-return? (ids/primitive-fn-id :any) :never))
  (is (not (rich/erased-return? (ids/primitive-fn-id :text) 'a)))
  (is (not (rich/erased-return? (ids/primitive-fn-id :text) :never)))
  (is (not (rich/erased-return? (ids/primitive-fn-id :any) :unverified-typedef))))


(deftest erased-union-return-requires-frozen-named-members
  (let [form [:union :null :fixture/entry]
        nested [:union :null {:groups [:list {:group-id :text :change-id :fixture/entry}]}]
        aliases {:fixture/entry (ids/fn-id "fixture" :entry)}
        any-id (ids/primitive-fn-id :any)]
    (is (rich/erased-return? any-id form aliases))
    (is (not (rich/erased-return? any-id form)))
    (is (not (rich/erased-return? (ids/primitive-fn-id :jsonb) form aliases)))
    (is (rich/erased-return? any-id nested aliases))
    (is (not (rich/erased-return? any-id nested)))
    (is (not (rich/erased-return? (ids/primitive-fn-id :jsonb) nested aliases)))
    (is (not (rich/erased-return? any-id [:union :null {"groups" :text}] aliases)))))


(deftest inline-record-return-requires-the-exact-stored-fields
  (let [type {:status :text :message :nullable-text}
        alias-id (ids/fn-id "fixture" :nullable-text)
        aliases (assoc (ids/primitive-fn-ids) :nullable-text alias-id)
        [record :as rows] (parse/inline-record-rows-for-return-type type aliases)
        return-id (:id record)
        field-id (ids/slot-id return-id :message)
        rows-by-id (group-by :id rows)]
    (is (rich/inline-record-return? rows-by-id return-id type aliases))
    (is (not (rich/inline-record-return? rows-by-id return-id type (dissoc aliases :nullable-text))))
    (is (not (rich/inline-record-return? rows-by-id return-id (assoc type :message :text) aliases)))
    (is (not (rich/inline-record-return? (assoc-in rows-by-id [field-id 0 :type-fn-id] (ids/primitive-fn-id :any))
                                         return-id type aliases)))))


(deftest callback-type-dependencies-pin-qualified-source-identities
  (let [definitions [{:namespace "core.refinements" :name :positive-int :refine {:base :int :constraint [:> 0]}}
                     {:namespace "other" :name :positive-int :refine {:base :text :constraint [:!= ""]}}]
        prepared (parse/prepare-module definitions {} {})
        entries (:definitions (source/verify-module (source/plan-module definitions prepared) prepared))
        by-id (into {} (map (juxt :identity identity)) entries)
        package {:prepared prepared :declarations (into {} (map (juxt :fn-id identity)) (vals (:defs-by-name prepared)))}
        lookup-type (named/lookup package by-id)
        frozen (named/evidence {} lookup-type {:positive-int :core.refinements/positive-int})
        id (ids/fn-id "core.refinements" :positive-int)]
    (is (= id (get-in frozen [:alias-ids :positive-int]) (get-in frozen [:alias-ids :core.refinements/positive-int])))
    (is (= [:refine :int [:> 0]] (get-in frozen [:aliases :positive-int])))
    (is (= #{id} (set (keys (:type-origins frozen)))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"source and row evidence"
          (named/evidence {} lookup-type {:positive-int :missing/positive-int})))))


(deftest named-callable-leaves-do-not-change-the-authored-anonymous-id
  (let [type [:fn {:arg :request} :response]
        [row] (records/inline-fn-type-rows-from-form type)
        id (:id row)
        rows {id [row]}
        named-ids {:request (ids/fn-id "fixture" :request) :response (ids/fn-id "fixture" :response)}]
    (is (rich/authored-callable-field? rows id type))
    (is (not (rich/callable-field? rows id type)))
    (is (rich/callable-field? rows id type named-ids))
    (is (not (rich/callable-field? rows id type (dissoc named-ids :response))))
    (is (not (rich/callable-field? rows id [:fn {:arg :fixture/request} :fixture/response] named-ids)))
    (is (not (rich/callable-field? rows (ids/primitive-fn-id :fn) type named-ids)))
    (is (not (rich/callable-field? {id [(assoc row :constraint [:fn {:arg :text} :text])]} id type named-ids)))))


(deftest callable-rename-pin-requires-the-alias-foreign-key-and-source-constraint
  (let [base {:namespace "fixture" :name :apply-one :args {:func {:type '[:fn {:arg a} b]}}
              :return-type :any}
        type [:fn {:request :jsonb} [:list :jsonb]]
        owner {:namespace "fixture" :name :query :parent :apply-one
               :args {:func {:as :storage-query :type type :description "Storage query"}}}
        prepared (parse/prepare-module [base owner] {} {})
        plan (source/plan-module [owner] prepared)
        result (first (:definitions (source/verify-module plan prepared)))
        id (ids/fn-id "fixture" :query)
        alias-id (ids/slot-id id :storage-query)
        field (ids/slot-id (ids/fn-id "fixture" :apply-one) :func)
        {rows :declaration-records contract :contract bindings :bindings} (:v2 result)
        index (group-by :id rows)
        [constraint] (records/inline-fn-type-rows-from-form type)
        check (fn [i] (rich/projected-callable-id id [field] [alias-id] contract i type))]
    (is (= :authored-source-equivalent (:verification result)))
    (is (= {:type type :description "Storage query"} (get-in result [:proposed :configure [:func]])))
    (is (= [:project [:storage-query]] (get-in result [:proposed :bind :func])))
    (is (= (:id constraint) (check index) (:type-override-fn-id (first bindings))))
    (is (nil? (check (dissoc index (:id constraint)))))
    (is (nil? (check (assoc-in index [alias-id 0 :source-slot-id] (random-uuid)))))
    (is (nil? (check (update-in index [(:id constraint) 0] assoc :constraint [:fn {} :text]))))))


(deftest named-leaves-in-a-callable-rename-have-their-own-frozen-declarations
  (let [base {:namespace "fixture" :name :apply-one :args {:func {:type '[:fn {:arg a} b]}} :return-type :any}
        request {:namespace "fixture" :name :request :type {:uri :text}}
        response {:namespace "fixture" :name :response :type {:status :int}}
        signature [:fn {:arg :request} :response]
        child {:namespace "fixture" :name :run :parent :apply-one :args {:func {:as :handler :type signature}}}
        declarations [base request response child]
        prepared (parse/prepare-module declarations {} {})
        owner (ids/fn-id "fixture" :run)
        target (ids/slot-id (ids/fn-id "fixture" :apply-one) :func)
        alias-slot (ids/slot-id owner :handler)
        entry (first (:definitions (source/verify-module (source/plan-module [child] prepared) prepared)))
        {:keys [declaration-records contract]} (:v2 entry)
        rows (group-by :id declaration-records)
        names {:request (ids/fn-id "fixture" :request) :response (ids/fn-id "fixture" :response)}
        package (snapshot/package-index prepared declarations)
        ctx (:context (snapshot/freeze-declarations package [owner]))
        evidence #(rich/projected-callable-id owner [target] [alias-slot] contract rows signature %)
        altered (assoc-in entry [:proposed :configure [:func] :type] [:fn {:arg :response} :request])]
    (is (= :authored-source-equivalent (:verification entry)))
    (is (= [:project [:handler]] (get-in entry [:proposed :bind :func])))
    (is (= names (select-keys (:alias-ids ctx) (keys names))))
    (is (= (get-in entry [:v2 :configurations [:func] :type-override-fn-id]) (evidence names)))
    (is (nil? (evidence (dissoc names :request))))
    (is (nil? (evidence {})))
    (is (nil? (:verification (first (:definitions (source/verify-module {:definitions [(dissoc altered :verification)]} prepared))))))))


(deftest canonical-callable-rows-require-the-exact-original-named-leaf-map
  (let [type [:fn {:arg :request} :response]
        [original] (records/inline-fn-type-rows-from-form type)
        id (:id original)
        names {:request (ids/fn-id "fixture" :request) :response (ids/fn-id "fixture" :response)}
        rows (group-by :id (persisted/encode-rows [original] names "fixture"))]
    (is (rich/callable-field? rows id type names))
    (is (not (rich/authored-callable-field? rows id type)))
    (is (not (rich/callable-field? rows id type (assoc names :request (random-uuid)))))
    (is (not (rich/callable-field? rows id type (dissoc names :response))))
    (is (not (rich/callable-field? rows (random-uuid) type names)))
    (is (= (:anonymous-hash original) (:anonymous-hash (first (get rows id)))))))


(deftest record-fields-retain-the-exact-checked-callable-contract
  (let [callable [:fn {:arg :any} :any :any :unknown]
        type {:recur callable}
        record-rows (parse/inline-record-rows-for-return-type type {})
        callable-rows (records/inline-fn-type-rows-from-form callable)
        id (:id (first record-rows))
        callable-id (:id (first callable-rows))
        rows (into (vec record-rows) callable-rows)
        prove #(rich/inline-record-return? (group-by :id %) id type {})]
    (is (prove rows))
    (is (not (prove record-rows)))
    (doseq [changed [(mapv #(if (= callable-id (:id %)) (assoc % :constraint [:fn {:arg :any} :any #{} :unknown]) %) rows)
                     (mapv #(if (= callable-id (:id %)) (assoc % :constraint [:fn {:arg :any} :any :any #{:jvm-server}]) %) rows)
                     (mapv #(if (= :slot (:kind %)) (assoc % :type-fn-id (ids/primitive-fn-id :fn)) %) rows)]]
      (is (not (prove changed))))))
