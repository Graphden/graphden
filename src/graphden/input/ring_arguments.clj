(ns graphden.input.ring-arguments
  "Optional Ring envelope fields at direct invocation boundaries."
  (:require
    [graphden.input.list-read-domain :as domain]))


(def request-type
  {:request-method :keyword :uri :text :query-string [:union :null :text]
   :headers [:map :text :text] :body [:union :input-stream :jsonb] :async-channel :any})


(defn complete
  [request]
  (if (and (map? request) (not (every? #(contains? request %) [:query-string :body :async-channel])))
    (merge {:query-string nil :body nil :async-channel nil} request)
    request))


(defn literal-call
  "Type and run the same completed literal when invoke directly consumes
   a Ring handler. Do not edit the stored row or other record arguments."
  [implementations native rows]
  (if (domain/control-op? native :invoke-one)
    (let [{:keys [arg func]} (:argument-paths native)
          [source & others] (filter #(= func (:target-path %)) rows)
          producer (get implementations (:ref-fn-id source))
          result (get-in producer [:root-entry :return])]
      (if (and (empty? others) (= "ref" (:expression-kind source))
               (= :ring-handler (get-in producer [:root-entry :constructor-kind]))
               (uuid? (:base-fn-id producer))
               (domain/native-source? producer (:base-fn-id producer) {:router :any :default-handler :any} result #{})
               (vector? result) (= :fn (first result)) (= {:request request-type} (second result)))
        (mapv (fn [row]
                (if (and (= arg (:target-path row)) (= "value" (:expression-kind row))
                         (:value-present row) (not (:resolver-fn-id row)) (map? (:value row))
                         (every? #(contains? (:value row) %) [:request-method :uri :headers]))
                  (update row :value complete)
                  row)) rows)
        rows))
    rows))


(defn complete-query
  "Supply the unused transport fields for a direct, query-only request.
   Supplied fields always go through the ordinary Ring validators."
  [request]
  (if (and (map? request) (not (every? #(contains? request %) (keys request-type))))
    (merge {:request-method :get :uri "" :headers {} :query-string nil :body nil :async-channel nil} request)
    request))
