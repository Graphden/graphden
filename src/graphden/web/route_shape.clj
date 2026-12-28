(ns graphden.web.route-shape
  "Recognize the Ring calling convention from the declared reitit data.
   A route returns [path {method {handler callback}}]. Middleware can adapt
   the request before the callback receives it."
  (:require
    [graphden.input.format :as input-format]))


(def allowed-handler-params
  "The positional Ring request supports static or single-request handlers."
  #{[] [:request]})


(defn valid-handler-lambda-params?
  "Nil leaves the parameters to the callable compiler."
  [params]
  (or (nil? params) (contains? allowed-handler-params (mapv keyword params))))


(defn- projected-ref
  [bindings form]
  (loop [[op target :as binding-form] form seen #{}]
    (case op
      :ref (when (keyword? target) target)
      :project (when (and (input-format/local-projection? binding-form)
                          (not (contains? seen target)))
                 (recur (or (get bindings (first target)) (get bindings target))
                        (conj seen target)))
      nil)))


(defn handler-index
  "Index references by qualified name or an unambiguous local label."
  [definitions]
  (let [local (into {} (keep (fn [[label [one & more]]] (when-not more [label one])))
                    (group-by :name definitions))]
    (into local (keep (fn [{label :name ns-name :namespace :as d}]
                        (when (and label ns-name)
                          [(keyword ns-name (name label)) d]))) definitions)))


(defn- resolve-label
  [index owner label]
  (when (keyword? label)
    (or (when (and (:namespace owner) (simple-keyword? label))
          (index (keyword (:namespace owner) (name label))))
        (index label))))


(defn- referenced
  [index {:keys [bind] :as owner} form]
  (when (vector? form) (resolve-label index owner (projected-ref bind form))))


(defn- method-contract
  [index method]
  (let [adapter (referenced index method (get-in method [:bind :value]))
        key-form (get-in adapter [:bind :key])
        value-form (get-in adapter [:bind :value])]
    (when (and (input-format/local-projection? (get-in method [:bind :key]))
               (#{[:value "handler"] [:value :handler]} key-form)
               (input-format/local-projection? value-form))
      (second value-form))))


(defn- route-contract
  [index owner]
  (some (fn [[port form]]
          (when (and (keyword? port) (vector? form) (= :list-builder (first form)) (= 2 (count (:items (second form)))))
            (let [[path data] (:items (second form))
                  entry (referenced index owner data)
                  wrapped? (contains? #{[:value "middleware"] [:value :middleware]} (get-in entry [:bind :key]))
                  method (if wrapped? (referenced index entry (get-in entry [:bind :map])) entry)]
              (when (input-format/local-projection? path)
                (when-let [field (method-contract index method)]
                  {:path (into (cond-> [port :item-1] wrapped? (conj :map) true (conj :value)) field)
                   :middleware? wrapped?
                   :field field})))))
        (:bind owner)))


(defn- inherited-contract
  [index root]
  (loop [pending [root] seen #{}]
    (when-let [d (first pending)]
      (let [id [(:namespace d) (:name d)]]
        (if (seen id)
          (recur (next pending) seen)
          (if-let [contract (route-contract index d)]
            contract
            (recur (into (vec (next pending))
                         (keep #(resolve-label index d %))
                         (or (:parents d) [(:parent d)]))
                   (conj seen id))))))))


(defn handlers
  "Resolve the handler edge of each concrete route through its
   declared list and dictionary projections. A middleware wrapper adds
   a separate map operation and therefore has a different call contract."
  [definitions]
  (let [index (handler-index definitions)]
    (keep (fn [{:keys [bind] :as route}]
            (when-let [{:keys [path field middleware?]} (inherited-contract index route)]
              (when-let [label (projected-ref bind (or (bind path) (bind field) (bind (first field))))]
                {:route route :middleware? middleware? :reference label :handler (resolve-label index route label)})))
          (filter (comp seq :bind) definitions))))
