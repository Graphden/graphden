(ns graphden.input.test-run-memo
  "Keep one test execution batch when a response reads its results repeatedly."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.input.test-selection-abi :as test-selection]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private app-test (partial ids/fn-id "app.test-api"))
(def ^:private route (ids/fn-id "app.routes" :api-tests-run))
(def ^:private handler (app-test :tests-run-handler))
(def ^:private results (app-test :_tests-results))
(def ^:private discover (app-test :_tests-discover))
(def ^:private execute (app-test :_tests-execute-selected))


(def ^:private request-fields
  {(app-test :_tests-run-fn-ids) :fn-ids
   (app-test :_tests-run-timeout-ms) :timeout-ms
   (app-test :_tests-run-platform?) :platform?})


(def ^:private indirect
  #{(ids/fn-id "core.system" :call) (ids/fn-id "core.system" :invoke)})


(defn- approved?
  [analysis {:keys [scopes]} local]
  (let [effectful (filter #(seq (get-in scopes [% :root-entry :effects])) local)
        [execute-scope & other] (filter #(= execute (get-in scopes [% :base-fn-id])) effectful)]
    (and execute-scope (empty? other)
         (not-any? #(indirect (get-in scopes [% :base-fn-id])) local)
         (every? #(set? (get-in scopes [% :root-entry :effects])) local)
         (every? (fn [scope]
                   (let [{:keys [fn-id args return]} (get-in scopes [scope :root-entry])
                         ports (if (= execute fn-id) #{:request :selected-ids :timeout-ms} #{:request})]
                     (and (#{execute discover} fn-id) (= ports (set (keys args)))
                          (domain/native? analysis scopes scope fn-id args return #{:db})))) effectful))))


(defn reads
  "The checked response readers share the authoritative batch in this request."
  [{:keys [closures expressions scopes] :as plan} analysis]
  (when (and (= route (:fn-id analysis)) (owned/owned-fn-id? route) (owned/owned-fn-id? handler))
    (let [[method & others] (keep (fn [[address closure]]
                                    (when (= [:closure handler (:scope closure)]
                                             ((juxt :op :target-id :scope) (expressions address)))
                                      closure)) closures)]
      (when (and method (empty? others) (= [:request] (:parameters method)))
        (let [[root prefix] (:scope method)
              calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
              creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
              fields (keep (fn [[address {:keys [op target-id]}]]
                             (when-let [field (request-fields target-id)]
                               (let [[owner scope] (first address)]
                                 (when (and (= :invoke op) (= owner root) (= (inc (count prefix)) (count scope))
                                            (= prefix (pop scope))
                                            (test-selection/request-field-read? analysis expressions scopes address field))
                                   [field address])))) calls)
              inputs (into {} fields)
              copies (into [] (keep (fn [[_ {:keys [op target-id scope]}]]
                                      (when (= [:invoke results] [op target-id]) scope))) calls)]
          (when (and (= (count fields) (count inputs) (count request-fields)) (next copies))
            (let [programs (mapv #(scoped/program analysis plan % (set (vals inputs)) creators
                                                  (partial approved? analysis plan)) copies)]
              (when (and (every? some? programs) (apply = programs))
                (zipmap copies (repeat (:fn-ids inputs)))))))))))
