(ns graphden.input.list-constructor-receipt
  "Versioned JSON-native constructor identity written with V2 list declarations."
  (:require
    [clojure.edn :as edn]
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.list-builder :as builder]
    [graphden.input.migration :as migration]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]
    [graphden.types.expansion :as expansion]))


(def tag "graphden.input/list-constructor/1")


(def ^:private append-only-tag "graphden.input/list-constructor/2")


(defn append-only?
  [descriptor-receipt]
  (and (vector? descriptor-receipt) (= append-only-tag (first descriptor-receipt))))


(defn receipt
  [{:keys [owner-id target-id binding-id items tail resolved-identity? explicit-binding?]} element-id return-id type]
  (let [element (types/list-elem type)
        schema (if (and (keyword? element) (not-any? #{element} (conj ids/primitive-names :never)))
                 [:list [:graphden.input/nominal (str element-id)]] type)]
    (cond-> [(if (= :append-only tail) append-only-tag tag)
             (str owner-id) (str target-id) (str element-id) (str return-id)
             (mapv #(not= :projection (:kind %)) items) (migration/stable-edn schema)]
      (or resolved-identity? explicit-binding?) (conj (str binding-id)))))


(defn- identities
  [descriptor-receipt]
  (when (and (vector? descriptor-receipt)
             (or (= tag (first descriptor-receipt)) (append-only? descriptor-receipt)))
    (let [[_ owner target element returned required schema binding] descriptor-receipt
          explicit? (= 8 (count descriptor-receipt))
          tokens (cond-> [owner target element returned] explicit? (conj binding))
          ids (when (every? string? tokens) (mapv parse-uuid tokens))]
      (when-not (and (#{7 8} (count descriptor-receipt)) ids (every? uuid? ids)
                     (vector? required) (every? boolean? required)
                     (string? schema) (< (count schema) 65536))
        (context/reject! :invalid-list-constructor {}))
      (let [[owner-id target-id element-id return-id binding-id] ids]
        (merge (if explicit? (builder/origin owner-id target-id binding-id) (builder/origin owner-id target-id))
               {:element-id element-id :return-id return-id :required required :schema schema
                :append-only? (append-only? descriptor-receipt)})))))


(defn linked-builder?
  "Check the owner, field and exact occurrence before exposing list operands."
  [link builder]
  (when-let [origin (identities (:constraint builder))]
    (and (= [] (:scope-path link))
         (= (:id builder) (:ref-fn-id link) (:builder-id origin))
         (= [(:target-id origin)] (:target-path link))
         (= (:id link) (:binding-id origin)) (= (:fn-id link) (:owner-id origin)))))


(defn linked-owner
  "Return the enclosing function only while its exact constructor link still exists."
  [builder read-link]
  (when-let [{:keys [builder-id binding-id]} (identities (:constraint builder))]
    (when (= builder-id (:id builder))
      (let [link (read-link binding-id)]
        (when (linked-builder? link builder) (:fn-id link))))))


(defn dependency-ids
  "Follow explicit descriptor FKs even for an empty prefix. Does not read EDN,
   resolve names or require the dependent types to have been loaded already."
  [descriptor-receipt]
  (if-let [{:keys [element-id return-id]} (identities descriptor-receipt)]
    (hash-set element-id return-id)
    #{}))


(defn parsed-origin
  [ctx descriptor-receipt]
  (when-let [{:keys [element-id schema] :as origin} (identities descriptor-receipt)]
    (let [type (try
                 (let [parsed (edn/read-string {:readers {}} schema)]
                   (when-not (= schema (migration/stable-edn parsed))
                     (context/reject! :invalid-list-constructor {}))
                   parsed)
                 (catch Error error
                   (if (= "java.lang.StackOverflowError" (Class/.getName (class error)))
                     (context/reject! :invalid-list-constructor {})
                     (throw error)))
                 (catch Exception _ (context/reject! :invalid-list-constructor {})))]
      (expansion/assert-finite! type)
      (let [element (types/list-elem type)
            nominal? (and (vector? element) (= :graphden.input/nominal (first element)))
            _ (when (and nominal? (not= element [:graphden.input/nominal (str element-id)]))
                (context/reject! :invalid-list-constructor {}))
            type (if nominal? [:list (:type (descriptor/resolve-descriptor ctx element-id))] type)]
        (expansion/assert-finite! type)
        (when-not (and (types/list-type? type) (types/well-formed? type))
          (context/reject! :invalid-list-constructor {}))
        (assoc (dissoc origin :schema) :list-type type :nominal-element? nominal?)))))
