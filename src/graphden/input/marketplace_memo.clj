(ns graphden.input.marketplace-memo
  "Share equivalent package lookups inside one read-only notice."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private market (partial ids/fn-id "app.marketplace"))


(def ^:private lookups
  {(market :_mkl-notice) (market :_mkl-row)
   (market :_mka-apply-notice) (market :_mka-row)})


(def ^:private query (ids/fn-id "web.crud" :query-entities))


(defn- read-only?
  [{:keys [scopes expressions]} analysis scope]
  (let [{:keys [argument-paths target-id root-entry]} (scopes scope)]
    (or (= #{} (:effects root-entry))
        (and (package/known? target-id)
             (= {:op :literal :value "package-version"}
                (select-keys (expressions [scope (:entity-type argument-paths)]) [:op :value]))
             (domain/native? analysis scopes scope query
                             {:entity-type :text :where [:map :keyword :any]}
                             [:list [:map :keyword :any]] #{:db})))))


(defn reads
  "The guard and selected arm can ask for the same row. Only reuse a
   checked program with the same request cell in the same root frame."
  [{:keys [scopes expressions frame-layouts] :as plan} analysis]
  (let [root (:fn-id analysis)
        [notice & more] (for [[[_ path :as scope] entry] scopes
                              :when (and (= 1 (count path)) (lookups (:target-id entry)))] scope)]
    (when (and notice (empty? more) (package/known? root))
      (let [id (:target-id (scopes notice))
            target (lookups id)
            local (filterv (partial scoped/inside? notice) (keys scopes))
            rows (filterv #(= target (:target-id (scopes %))) local)
            frame (set (get-in frame-layouts [[root []] :scopes]))
            [field & others] (filter #(= :request (:name %)) (get-in analysis [:public-input :root :fields]))
            anchor (:address field)]
        (when (and (package/known? id) (package/known? target) (next rows)
                   (empty? others) (= [root []] (first anchor)) (= :input-field (:kind field))
                   (every? frame rows) (every? (partial read-only? plan analysis) local))
          (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
                creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
                programs (mapv #(scoped/program analysis plan % #{anchor} creators (constantly true)) rows)]
            (when (and (first programs) (apply = programs))
              (zipmap rows (repeat anchor)))))))))
