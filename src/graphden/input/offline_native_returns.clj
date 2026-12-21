(ns graphden.input.offline-native-returns
  "Recover an erased set return only for an unchanged polymorphic native
   whose archived declaration and trusted implementation agree."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-revisions :as revisions]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.types :as records]
    [graphden.types.core :as types]))


(def ^:private sequence-id (ids/primitive-fn-id :sequence))


(defn- descriptor
  [{:keys [installed original]} id {:keys [signature]}]
  (let [{:keys [args return physical-abi]} signature
        local (installed id)]
    (when (and (keyword? (:name signature)) (string? (:namespace signature))
               (= sequence-id (get-in local [0 :return-type-fn-id]))
               (vector? return) (= :set (first return)) (= 2 (count return))
               (types/type-var? (second return)) (= 1 (count args)) (keyword? (ffirst args)))
      (let [[k arg] (first args)
            slot (ids/slot-id id k)
            [row & others] (records/inline-fn-type-rows-from-form return)
            result (:id row)]
        (when (and (= id (:fn-id signature)) (empty? (:effects signature))
                   (= [:list (second return)] arg)
                   (= {k {:field-id slot :type-id sequence-id :required true}} (:arguments physical-abi))
                   (= (:namespace signature) (get-in local [0 :namespace-id]))
                   (= (name (:name signature)) (get-in local [0 :name]))
                   (= [slot] (mapv :slot-id (second local)))
                   (= [{:name (name k) :id slot :type-fn-id sequence-id :required true}] (nth local 2))
                   (every? empty? (drop 3 local))
                   (= :fn (:kind row)) (empty? others) (uuid? result)
                   (= result (:return-type-id physical-abi))
                   (migration/same-edn? (assoc-in local [0 :return-type-fn-id] result) (original id)))
          (dissoc row :kind))))))


(defn- unused?
  [source plan {:keys [id anonymous-hash]} version]
  (and (string? anonymous-hash)
       (not-any? #(or (= id (:id %)) (= id (:fn-id %)) (= version (:id %))
                      (= anonymous-hash (:anonymous-hash %)))
                 (for [data [source (:changes plan) (:additions plan)]
                       kind [:fn :fn-version]
                       row (get data kind)] row))))


(def ^:private version-fields
  [:name :description :constraint :base-fn-id :element-fn-id :return-type-fn-id
   :anonymous-hash :expects-effects :lambda-params :input-type-fn-id])


(defn- restore
  [source {:keys [histories root] :as ctx} plan id row verify]
  (let [birth (revisions/single-root-event root (get-in histories [:fn id]))
        owner (some #(when (= id (:id %)) %) (:fn source))
        input (get-in ctx [:target :fns id :input-type-fn-id])
        result (:id row)
        version (when birth (migration/derived-id :native-return-version result (:id birth)))
        rewrite (fn [rows key]
                  (mapv #(if (= key (:id %)) (assoc % :return-type-fn-id result) %) rows))]
    (when (and birth owner (uuid? input) (= id (:fn-id birth)) (empty? (:parent-ids owner))
               (not-any? owner [:org-id :branch-local? :base-fn-id :anonymous-hash :input-type-fn-id])
               (not-any? birth [:author-id :author-label :change-id :input-type-fn-id])
               (= sequence-id (:return-type-fn-id owner) (:return-type-fn-id birth))
               (migration/same-edn? (mapv owner version-fields) (mapv birth version-fields))
               (not (get-in plan [:mapping :return-type-origins id]))
               (= [(assoc owner :input-type-fn-id input)] (filter #(= id (:id %)) (get-in plan [:changes :fn])))
               (= [(assoc birth :input-type-fn-id input)] (filter #(= id (:fn-id %)) (get-in plan [:changes :fn-version])))
               (unused? source plan row version)
               (verify id row))
      (-> plan
          (update-in [:changes :fn] rewrite id)
          (update-in [:changes :fn-version] rewrite (:id birth))
          (update-in [:additions :fn] (fnil conj []) row)
          (update-in [:additions :fn-version] (fnil conj [])
                     (merge (select-keys birth [:branch-id :created-at])
                            (select-keys row [:constraint :anonymous-hash])
                            {:id version :fn-id result}))
          (assoc-in [:mapping :return-type-origins id]
                    {:source-type-fn-id sequence-id :target-type-fn-id result
                     :source-versions {(:id birth) sequence-id}})))))


(defn replay
  [source ctx plan trusted verify]
  (reduce (fn [current id]
            (if-let [row (descriptor ctx id (trusted id))]
              (or (restore source ctx current id row verify) current)
              current))
          plan (sort (keys trusted))))
