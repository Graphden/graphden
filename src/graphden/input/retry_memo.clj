(ns graphden.input.retry-memo
  "Share the result of one attempt between the retry guard and its two arms."
  (:require
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private step (ids/fn-id "core.concurrency" :_retry-step))
(def ^:private outcome (ids/fn-id "core.concurrency" :_retry-outcome))
(def ^:private invoke (ids/fn-id "core.system" :call-noargs))
(def ^:private attempt (ids/fn-id "core.system" :try))
(def ^:private fix-id (ids/fn-id "core.recursion" :fix))


(defn- step-reads
  [{:keys [scopes expressions frame-layouts] :as plan} analysis creators
   [[owner path] {:keys [scope call-sites parameters]}]]
  (let [anchor (:address (first (filter #(= :input (:name %)) call-sites)))
        local (get-in frame-layouts [scope :scopes])
        tries (filterv #(= outcome (get-in scopes [% :target-id])) local)
        input (fn [s]
                (let [calls (filter #(and (scoped/inside? s %) (= invoke (get-in scopes [% :base-fn-id])))
                                    (keys scopes))]
                  (when (= 1 (count calls))
                    (let [call (first calls)
                          port [call (get-in scopes [call :argument-paths :func])]]
                      (when (= :read (get-in expressions [port :op]))
                        (get-in expressions [port :source]))))))]
    (when (and (= fix-id (get-in scopes [owner :base-fn-id])) (= path [(ids/slot-id fix-id :step)])
               (= [:input :self] parameters) (= 2 (count call-sites))
               (= scope (first anchor)) (= :supplied (get-in expressions [anchor :op]))
               (= 3 (count tries)) (every? #(= attempt (get-in scopes [% :base-fn-id])) tries))
      (let [source (input (first tries))]
        (when (and source (= owner (first source)))
          (let [programs (mapv #(scoped/program analysis plan % #{source} creators (constantly true)) tries)]
            (when (and (first programs) (apply = programs))
              (zipmap tries (repeat anchor)))))))))


(defn reads
  "The fix callback allocates a fresh input cell on each recursion."
  [{:keys [expressions closures] :as plan} analysis]
  (let [steps (filter #(= step (get-in expressions [(key %) :target-id])) closures)]
    (when (seq steps)
      (let [calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
            creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))]
        (reduce (fn [m entry] (merge m (step-reads plan analysis creators entry))) {} steps)))))
