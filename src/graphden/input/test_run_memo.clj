(ns graphden.input.test-run-memo
  "Keep one test execution batch when a response reads its results repeatedly."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.package-identity :as package]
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


(defn- handler-reads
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


(defn- request-program
  "One copy of the batch can own the public request record while its
   siblings read that same record. Compare all copies with this sole
   supplied input represented by a common external cell. The executing
   plan retains its record, presence checks and every field validator."
  [{:keys [expressions whole-record-inputs] :as plan} analysis]
  (let [routes (get-in analysis [:public-input :routes])
        request-routes (into {} (filter #(= :request (ffirst %))) routes)
        {:keys [address required whole-bindable?]} (get routes [:request])
        {:keys [op fields type]} (expressions address)
        leaves (set (map second fields))
        external [[(:fn-id analysis) []] [::request]]]
    (when (and required whole-bindable? (= :record op) (= :any (get whole-record-inputs address))
               (seq fields) (= (count leaves) (count fields))
               (= (conj leaves address) (into #{} (keep #(when (= :input-field (:kind %)) (:address %))) (vals request-routes)))
               (every? (fn [[field child]]
                         (and (= child (get-in routes [[:request field] :address]))
                              (= :supplied (:op (expressions child))))) fields)
               (not-any? #(or (leaves (:source %)) (leaves (:default-source %)) (= address (:default-source %)))
                         (vals expressions)))
      (let [without-leaves #(apply dissoc % leaves)
            redirect #(if (= address (:source %)) (assoc % :source external) %)
            cells (assoc (update-vals (without-leaves expressions) redirect)
                         address {:op :read :source external :type type})]
        [external
         (-> plan
             (assoc :expressions cells)
             (update :value-obligations without-leaves)
             (update :container-obligations without-leaves)
             (update :host-input-domains without-leaves)
             (update :whole-record-inputs #(dissoc (without-leaves %) address)))
         (update-in analysis [:public-input :routes] #(apply dissoc % (keys request-routes)))]))))


(defn- selection-at
  "A single-selection caller supplies one computed selection and two nil
   options. Use the same three cells across every batch copy."
  [{:keys [expressions scopes]} analysis [_ path :as root]]
  (let [owner (get-in analysis [:scopes path :fn-id] (:fn-id analysis))
        local? (fn [[at]]
                 (and (= root (first at))
                      (= owner (get-in analysis [:scopes path :bindings at :origin-fn-id]))))
        cells (filter local? expressions)
        selections (filter #(= :invoke (:op (val %))) cells)
        options (filter #(= [:literal nil] ((juxt :op :value) (val %))) cells)
        [[address {:keys [target-id scope]}]] selections
        local (when scope (filter #(scoped/inside? scope (key %)) scopes))]
    (when (and (= 1 (count selections)) (= 2 (count options)) (seq local)
               (package/known? target-id) (= root (first address))
               (and (seq (second scope)) (= path (pop (second scope))) (= (first root) (first scope)))
               (every? (fn [[_ {:keys [base-fn-id root-entry]}]]
                         (and (= #{} (:effects root-entry)) (not (indirect base-fn-id)))) local)
               (every? (fn [[at cell]]
                         (let [{:keys [binding-id origin-fn-id expression]} (get-in analysis [:scopes path :bindings at])]
                           (and (uuid? binding-id) (= owner origin-fn-id)
                                (= (if (= address at) {:kind :ref :fn-id target-id} {:kind :value :value nil}) expression)
                                (not (:resolver-call? cell)))))
                       (concat selections options)))
      {:anchor address :cells (into #{address} (map key) options)})))


(defn- selection-owner
  [plan analysis copies]
  (let [base (app-test :_tests-run-apply)
        roots (for [[path node] (:scopes analysis)
                    :when (some #(= base (:origin-fn-id %)) (vals (:bindings node)))
                    :let [root [(:fn-id analysis) path]]
                    :when (every? #(scoped/inside? root %) copies)]
                [root (:fn-id node)])]
    (when (= 1 (count roots))
      (let [[[root owner]] roots]
        (when (or (empty? (second root))
                  (and (package/known? owner)
                       (not-any? #(scoped/inside? (:scope %) root) (vals (:closures plan)))))
          root)))))


(defn- direct-reads
  [{:keys [expressions scopes closures] :as plan} analysis]
  (let [owner (:fn-id analysis)
        calls (filter #(#{:invoke :closure} (:op (val %))) expressions)
        copies (into [] (keep (fn [[_ {:keys [op target-id scope]}]]
                                (when (= [:invoke results] [op target-id]) scope))) calls)]
    (when (and (next copies)
               (not-any? (fn [copy] (some #(scoped/inside? (:scope %) copy) (vals closures))) copies))
      (when-let [root (selection-owner plan analysis copies)]
        (when-let [[external adjusted model] (request-program plan analysis)]
          (let [fields (for [[[scope :as address] {:keys [op target-id]}] calls
                             :when (and (= scope root [owner []]) (= :invoke op) (package/known? target-id))
                             field [:fn-ids :timeout-ms :platform?]
                             :when (test-selection/request-field-read? analysis expressions scopes address field)]
                         [field address])
                inputs (into {} fields)
                {:keys [anchor cells]} (if (seq fields)
                                         (when (= 3 (count fields) (count inputs))
                                           {:anchor (:fn-ids inputs) :cells (set (vals inputs))})
                                         (selection-at plan analysis root))]
            (when (and anchor (= 3 (count cells)))
              (let [creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
                    anchors (conj cells external)
                    programs (mapv #(scoped/program model adjusted % anchors creators
                                                    (partial approved? analysis plan)) copies)]
                (when (and (every? some? programs) (apply = programs))
                  (zipmap copies (repeat anchor)))))))))))


(defn reads
  "Share only identical batches within the current request."
  [plan analysis]
  (or (handler-reads plan analysis)
      (let [base (app-test :_tests-run-apply)]
        (when (and (get-in analysis [:public-input :routes [:request] :required])
                   (package/known? (:fn-id analysis)) (package/known? base)
                   (some #(= results (:target-id %)) (vals (:expressions plan))))
          (direct-reads plan analysis)))))
