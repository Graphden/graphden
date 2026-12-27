(ns graphden.input.captured-effects
  "Separate time read by the current call from a timestamp supplied by its caller."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private indirect
  #{(ids/fn-id "core.system" :call) (ids/fn-id "core.system" :invoke)})


(defn- writer
  [analysis expressions address]
  (loop [at address seen #{}]
    (when-not (seen at)
      (let [{:keys [op source] :as cell} (expressions at)
            binding (get-in analysis [:scopes (second (first at)) :bindings at])]
        (case op
          :read (when (and source (not-any? cell [:presence-source :default-source :nil-when-absent?])
                           (= [:projection source] ((juxt :mode :source) (:reference binding)))
                           (= {:kind :projection :scope (first source) :path (second source)} (:expression binding)))
                  (recur source (conj seen at)))
          :invoke (when (and (seq seen) (not (:resolver-call? cell))
                             (domain/value-scope analysis expressions at))
                    at)
          nil)))))


(defn- inside-clock?
  [scopes scope]
  (let [{:keys [base-fn-id root-entry]} (scopes scope)]
    (or (contains? (:effects root-entry) :time) (indirect base-fn-id))))


(defn time-inputs
  "An external producer runs in its own lazy cell. Only a checked projection
   of that cell may share already computed time across repeated database
   calls. Keep the actual cell in the cache key and preserve effect checks."
  [{:keys [scopes expressions]} analysis]
  (let [candidates (into #{} (keep (fn [[scope {:keys [effects]}]]
                                     (when (and (contains? effects :time) (contains? effects :db)) scope))) scopes)]
    (when (seq candidates)
      (let [internal (filterv (partial inside-clock? scopes) (keys scopes))
            inputs (for [[[scope :as address] cell] expressions
                         :when (and (candidates scope) (= :read (:op cell)))
                         :let [[owner :as source] (writer analysis expressions address)
                               producer (:scope (expressions source))]
                         :when (and producer (scoped/inside? owner scope) (not= owner scope)
                                    (contains? (:effects (scopes producer)) :time)
                                    (not (scoped/inside? scope producer))
                                    (not-any? (partial scoped/inside? scope) internal))]
                     [scope source])
            by-target (group-by #(vector (get-in scopes [(first %) :target-id]) (second %)) inputs)
            repeated (mapcat #(when (next (distinct (map first %))) %) (vals by-target))]
        (update-vals (group-by first repeated) #(mapv second %))))))
