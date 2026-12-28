(ns graphden.crud.typed-rename-reconstruction-test
  "Public input names change independently of field, scope and type identities."
  (:require
    [cheshire.core :as json]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.type-check :as tc]
    [graphden.crud.types-api :as ta]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.interface :as exec]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.rows :as rows]
    [graphden.storage.protocol.core :as sp]
    [graphden.types.core :as types]
    [graphden.types.diagnostics :as diag]))


(use-fixtures :once (setup/create-container-fixture) exec/with-isolated-rich-types)


(defn- with-editor
  [test-fn]
  (binding [diag/*diagnostics-override* (atom {})
            types/*type-aliases-override* (atom {})
            cr/*per-org-aliases-override* (atom {})]
    (let [storage (setup/create-test-storage)]
      (try (test-fn (setup/default-registry-ctx storage))
           (finally (sp/close storage))))))


(defn- record!
  [storage data fields]
  (let [row (sp/create-entity storage :fn data)]
    (doseq [[position field] (map-indexed vector fields)]
      (setup/attach-slot! storage (:id row) (:id field) position))
    row))


(defn- child!
  [storage parent data]
  (let [id (random-uuid)
        input (or (:input-type-fn-id parent) (:id parent))]
    (binding [access/*package-input-types* {id input}]
      (sp/create-entity storage :fn (assoc data :id id :parent-ids [(:id parent)] :input-type-fn-id input)))))


(defn- checked-signature
  [{:keys [storage] :as ctx} owner]
  (let [result (tc/type-check-fn-and-dependents! ctx storage (:id owner))]
    (is (nil? result) (pr-str result))
    (registry/rich-type-of-id (:id owner))))


(defn- renamed-child!
  [storage type-id]
  (let [field (setup/create-slot! storage "input" type-id)
        source (record! storage {:name "rename-source"} [field])
        child (child! storage source {:name "renamed-child"})
        row (setup/create-input! storage (:id child) [(:id field)] {:public-name "event"})]
    {:child child :field field :row row :source source}))


(deftest primitive-type-on-renamed-slot-survives-recheck
  (with-editor
    (fn [{:keys [storage] :as ctx}]
      (let [{:keys [child field row]} (renamed-child! storage :any)
            override (get setup/primitive-fn-ids :text)]
        (setup/create-input! storage (:id child) [(:id field)] {:type-override-fn-id override})
        (is (= {:event :text} (:args (checked-signature ctx child))))
        (is (= [(:id field)] (:target-path (rows/normalize (sp/read-entity storage :input-binding (:id row))))))
        (is (= "input" (:name (sp/read-entity storage :slot (:id field)))))
        (setup/bind-value! storage (:id child) (:id field) "ready")
        (is (= {} (:args (checked-signature ctx child))))))))


(defn- namespaced-records!
  [storage field-name type-name]
  (mapv (fn [namespace-name type]
          (let [nsp (sp/create-entity storage :ns {:name namespace-name})
                field (setup/create-slot! storage field-name type)]
            (record! storage {:name type-name :namespace-id (:id nsp)} [field])))
        ["left" "right"] [:int :text]))


(deftest namespaced-rename-type-keeps-its-identity
  (with-editor
    (fn [{:keys [storage] :as ctx}]
      (let [[left right] (namespaced-records! storage "kind" "event")
            {:keys [child field]} (renamed-child! storage (:id right))]
        (is (not= (:id left) (:id right)))
        (is (= (:id right) (:type-fn-id (sp/read-entity storage :slot (:id field)))))
        (is (= {:event {:kind :text}} (:args (checked-signature ctx child))))))))


(deftest declared-return-type-retains-its-namespace
  (with-editor
    (fn [{:keys [storage] :as ctx}]
      (let [[left right] (namespaced-records! storage "payload" "result")
            field (setup/create-slot! storage "payload" :text)
            source (record! storage {:name "return-source"} [field])
            child (child! storage source {:name "declared-return" :return-type-fn-id (:id right)})]
        (setup/bind-value! storage (:id child) (:id field) "ok")
        (is (not= (:id left) (:id right)))
        (is (= (:id right) (:return-type-fn-id (sp/read-entity storage :fn (:id child)))))
        (is (= {:payload :text} (:return (checked-signature ctx child))))))))


(deftest materialized-type-namespace-keeps-the-registration-contract
  (with-editor
    (fn [{:keys [storage] :as ctx}]
      (let [nsp (sp/create-entity storage :ns {:name "versioned@1-2-0"})
            type-row (sp/create-entity storage :fn
                                       {:name "result" :namespace-id (:id nsp)
                                        :element-fn-id (get setup/primitive-fn-ids :int)})
            {:keys [child field]} (renamed-child! storage (:id type-row))]
        (cr/refresh-type-registries-from-storage! ctx)
        (is (types/alias-registered? (keyword "versioned@1-2-0" "result")))
        (is (= (:id type-row) (:type-fn-id field)))
        (is (= {:event [:list :int]} (:args (checked-signature ctx child))))))))


(deftest anonymous-callable-rename-survives-wire-and-stored-recheck
  (doseq [shape [[:fn {:item :int} :int #{} #{:jvm-server}]
                 [:fn {} [:list [:map :text :int]] #{:db} #{:browser-main}]
                 [:map :keyword [:fn {} :int #{} #{:browser-main}]]
                 [:list [:map :keyword [:fn {:input :text} :int #{:db :network} #{:jvm-server :browser-main}]]]]]
    (with-editor
      (fn [{:keys [storage] :as ctx}]
        (let [decoded (ta/json->type (json/parse-string (json/generate-string shape)))
              stored (sp/create-entity storage :fn {:constraint decoded})
              {:keys [child field]} (renamed-child! storage (:id stored))]
          (is (= shape decoded))
          (is (= (:id stored) (:type-fn-id field)))
          (is (= shape (:constraint (sp/read-entity storage :fn (:id stored)))))
          (is (= {:event shape} (:args (checked-signature ctx child)))))))))


(deftest inherited-name-can-be-overridden-at-one-leaf
  (with-editor
    (fn [{:keys [storage] :as ctx}]
      (let [{:keys [child field]} (renamed-child! storage :text)
            left (child! storage child {:name "left-use"})
            right (child! storage child {:name "right-use"})]
        (setup/create-input! storage (:id left) [(:id field)] {:public-name "message"})
        (is (= {:message :text} (:args (checked-signature ctx left))))
        (is (= {:event :text} (:args (checked-signature ctx right))))
        (is (= {:event :text} (:args (checked-signature ctx child))))))))


(deftest repeated-reference-names-are-local-to-their-occurrences
  (with-editor
    (fn [{:keys [storage] :as ctx}]
      (let [field (setup/create-slot! storage "input" :text)
            source (record! storage {:name "message"} [field])
            producer (child! storage source {:name "producer" :return-type-fn-id (:id source)})
            left (setup/create-slot! storage "left" (:id source))
            right (setup/create-slot! storage "right" (:id source))
            container (record! storage {:name "pair"} [left right])
            consumer (child! storage container {:name "consumer"})]
        (doseq [[target label] [[left "start"] [right "end"]]]
          (let [edge (setup/bind-ref! storage (:id consumer) (:id target) (:id producer))]
            (setup/create-input! storage (:id consumer) [(:id field)]
                                 {:scope-path [(:id edge)] :public-name label})))
        (is (= {:left {:start :text} :right {:end :text}}
               (:args (checked-signature ctx consumer))))
        (is (= {:input :text} (:args (checked-signature ctx producer))))))))
