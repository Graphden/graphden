(ns graphden.input.offline-login
  "Recover the login page's provider dictionary from its three typed readers."
  (:require
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.types.field-receipt :as receipt]))


(def ^:private login (ids/fn-id "app.auth-pages" :auth-login-page))
(def ^:private domain [:map :text :any])


(defn- claim
  [idx input field]
  (let [member (one (filter #(= field (:slot-id %)) (get-in idx [:members input])))]
    [(str field) (str (get-in idx [:fields field :type-fn-id])) (str (:id member)) (:position member) domain]))


(defn- proposal
  [idx graph uses original _]
  (let [sites (fn [k n]
                (let [readers (original #(:readers (routes/supplied-reader-ownership graph login k)))
                      addresses (set (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]])) readers))]
                  (prove! (= n (count readers) (count addresses)))
                  (sort addresses)))
        providers (sites :providers 3)
        field (paths/slot idx login "providers")
        input (get-in idx [:fns login :input-type-fn-id])]
    (prove! (= [receipt/tag [(claim idx input field)]] (get-in idx [:fns input :constraint])))
    (doseq [[via path] providers]
      (let [reader (get-in idx [:by-id (last via) :ref-fn-id])
            target (get-in idx [:fns reader :input-type-fn-id])
            constraint (get-in idx [:fns target :constraint])]
        (prove! (and (receipt/receipt? constraint)
                     (= (get-in idx [:fields field :type-fn-id]) (get-in idx [:fields (one path) :type-fn-id]))
                     (some #{(claim idx target (one path))} (second constraint))))))
    [{:changes [{:rows (mapv #(paths/project login field %) providers)}
                {:rows (mapv #(paths/project login (paths/slot idx login "telegram") %) (sites :telegram 2))}]}]))


(defn replay
  [source plan history original trusted]
  (if (and (:graph history) (= 1 (count (:branch source)))
           (some #(= [:rename-projection-required login] ((juxt :code :id) %)) (:exceptions plan)))
    (try
      (let [idx (ordinary/index-target source plan)
            input (get-in idx [:fns login :input-type-fn-id])
            constraint [receipt/tag [(claim idx input (paths/slot idx login "providers"))]]
            attach (fn [row] (prove! (nil? (:constraint row))) (assoc row :constraint constraint))
            base (-> plan
                     (update-in [:additions :fn] changes/revise :id input attach)
                     (update-in [:additions :fn-version] changes/revise :fn-id input attach))
            candidate (mounted/replay source base history original trusted
                                      {:operations {login true} :observe-at proposal :labels [:providers :telegram]
                                       :version-kind :login-input})]
        (if (identical? candidate base) plan candidate))
      (catch clojure.lang.ExceptionInfo error
        (if (= "graphden.input.offline-reader-paths" (some-> error ex-data :type namespace)) plan (throw error))))
    plan))
