(ns graphden.input.named-compound-record-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.runtime :as runtime]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.source :as source]
    [graphden.input.source-named-types :as named]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.input.stored-named-types-test :as fixtures]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]))


(def forms
  [{:name :bundle :type {:nested {:value :int :data :text} :value [:list :text]
                         :run [:fn {:arg :text} :text #{} #{:jvm-server}]}}
   {:name :read :args {:arg :text} :return-type :text}
   {:name :bundle-value :parent :bundle :args {:run {:ref :read} :nested {:value {:value 3 :data "nested"}} :value {:value ["top"]}}}
   {:name :apply-bundle :args {:arg :bundle} :return-type :text}
   {:name :root :parent :apply-bundle :args {:arg {:ref :bundle-value}}}])


(deftest nested-and-callable-fields-preserve-rows-and-their-own-checked-domain
  (binding [registry/*rich-types-override* (atom {:by-id {} :by-name {}})
            registry/*per-org-rich-override* (atom {})
            types/*type-aliases-override* (atom {})]
    (let [natives {:read (fn [args _] (runtime/resolve-arg args :arg))
                   :apply-bundle (fn [args _] (let [b (runtime/resolve-arg args :arg)] ((:run b) (:data (:nested b)))))}
          {:keys [source stored cold frozen]} (fixtures/fixture forms :root natives)
          owner (ids/fn-id "empty-record-fixture" :bundle)
          schema (:type (descriptor/resolve-descriptor cold owner))
          nested-id (get-in cold [:fields (ids/slot-id owner :nested) :type-fn-id])
          witnessed (set (map ffirst (:source-field-types frozen)))]
      (is (contains? witnessed (ids/slot-id owner :value)))
      (is (not (contains? witnessed (ids/slot-id nested-id :value))))
      (is (= {:nested {:value :int :data :text} :value [:list :text]
              :run [:fn {:arg :text} :text #{} #{:jvm-server}]} schema))
      (doseq [p [source stored]]
        (is (= "nested" ((:invoke p) {} {})))))))


(deftest altered-child-fields-and-callable-rows-cannot-certify-the-named-schema
  (let [ds (mapv #(assoc % :namespace "proof") (take 1 forms))
        prep (parse/prepare-module ds {} {})
        package (snapshot/package-index prep ds)
        entries (into {} (map (juxt :identity identity)) (:definitions (source/verify-module (source/plan-module ds prep) prep)))
        id (ids/fn-id "proof" :bundle)
        path [id :v2 :declaration-records]
        rows (get-in entries path)
        row-sids (mapv :id rows)
        idx (fn [pred] (java.util.List/.indexOf row-sids (:id (first (filter pred rows)))))
        nested (idx #(and (= :fn (:kind %)) (:anonymous-hash %) (nil? (:constraint %))))
        fn-row (idx #(types/fn-type? (:constraint %)))
        nested-member (idx #(and (= :fn-slot (:kind %)) (= (:fn-id %) (:id (get rows nested)))))
        lookup (fn [entries] ((named/lookup package entries) :proof/bundle))]
    (is (= id (:id (:row (lookup (update-in entries path #(vec (reverse %))))))))
    (doseq [changed [(update-in entries path #(vec (concat (subvec % 0 nested) (subvec % (inc nested)))))
                     (update-in entries path conj (get rows fn-row))
                     (assoc-in entries (into path [nested :anonymous-hash]) "wrong")
                     (assoc-in entries (into path [nested-member :position]) 42)
                     (assoc-in entries (into path [fn-row :constraint 4]) #{:browser-main})]]
      (is (= :named-record-evidence-required
             (try (lookup changed) nil (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))))))


(deftest a-nested-collection-erased-to-sequence-needs-its-own-field-evidence
  (let [source [{:namespace "proof" :name :box :type {:nested {:names [:list :text]}}}]
        prepared (parse/prepare-module source {} {})
        package (snapshot/package-index prepared source)
        entries (into {} (map (juxt :identity identity)) (:definitions (source/verify-module (source/plan-module source prepared) prepared)))]
    (is (= :named-record-evidence-required
           (try ((named/lookup package entries) :proof/box)
                nil
                (catch clojure.lang.ExceptionInfo error (:code (ex-data error))))))))
