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


(defn receipt
  [{:keys [owner-id target-id items]} element-id return-id type]
  (let [element (types/list-elem type)
        schema (if (and (keyword? element) (not (some #{element} (conj ids/primitive-names :never))))
                 [:list [:graphden.input/nominal (str element-id)]] type)]
    [tag (str owner-id) (str target-id) (str element-id) (str return-id)
     (mapv #(not= :projection (:kind %)) items) (migration/stable-edn schema)]))


(defn parsed-origin
  [ctx descriptor-receipt]
  (when (and (vector? descriptor-receipt) (= tag (first descriptor-receipt)))
    (let [[_ owner target element returned required schema] descriptor-receipt
          ids (when (and (= 7 (count descriptor-receipt)) (every? string? [owner target element returned]))
                (mapv parse-uuid [owner target element returned]))]
      (when-not (and (= 4 (count ids)) (every? uuid? ids)
                     (vector? required) (every? boolean? required)
                     (string? schema) (< (count schema) 65536))
        (context/reject! :invalid-list-constructor {}))
      (let [type (try
                   (let [parsed (edn/read-string {:readers {}} schema)]
                     (when-not (= schema (migration/stable-edn parsed))
                       (context/reject! :invalid-list-constructor {}))
                     parsed)
                   (catch StackOverflowError _ (context/reject! :invalid-list-constructor {}))
                   (catch Exception _ (context/reject! :invalid-list-constructor {})))]
        (expansion/assert-finite! type)
        (let [element (types/list-elem type)
              nominal? (and (vector? element) (= :graphden.input/nominal (first element)))
              _ (when (and nominal? (not= element [:graphden.input/nominal (str (nth ids 2))]))
                  (context/reject! :invalid-list-constructor {}))
              type (if nominal? [:list (:type (descriptor/resolve-descriptor ctx (nth ids 2)))] type)]
          (expansion/assert-finite! type)
          (when-not (and (types/list-type? type) (types/well-formed? type))
            (context/reject! :invalid-list-constructor {}))
          (merge (builder/origin (first ids) (second ids))
                 {:element-id (nth ids 2) :return-id (nth ids 3) :required required :list-type type :nominal-element? nominal?}))))))
