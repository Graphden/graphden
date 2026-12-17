(ns graphden.input.stored-value-program
  "Reuse a checked value program at independent call sites in one authorized snapshot."
  (:require
    [graphden.input.context :as context]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.runtime :as input]
    [graphden.types.core :as types]))


(defn- enters
  [calls path]
  (some calls path))


(defn- at-argument?
  [calls field scope path]
  (and (calls (peek scope))
       (= 1 (count (filter calls scope)))
       (= [field] path)))


(defn- independent-reference?
  [calls field owner row]
  ;; The detached input preserves the argument slot. Public declarations
  ;; and projections can address it, but never a descendant of the call.
  (let [scope (:scope-path row)
        source (:projection-scope-path row)
        projection? (= "projection" (:expression-kind row))]
    (or (= owner (:fn-id row))
        (and (not= owner (:resolver-fn-id row))
             (not= owner (:type-override-fn-id row))
             (or (not (enters calls source))
                 (and projection? (at-argument? calls field source (:projection-path row))))
             (or (not (enters calls scope))
                 (and (at-argument? calls field scope (:target-path row))
                      (or projection?
                          (and (true? (:public-root row)) (nil? (:expression-kind row)) (not (:value-present row))))
                      (not-any? some? (map row [:type-override-fn-id :resolver-fn-id :required :terminal]))))))))


(defn- checked-interface
  [ctx compiled owner field returned]
  (let [analysis (:analysis compiled)
        signature (get-in analysis [:scopes [] :signature])
        [argument & others] (get-in analysis [:public-input :root :fields])
        contract (descriptor/resolve-contract ctx owner)
        declared (descriptor/find-node contract [field])
        result (descriptor/resolve-descriptor ctx returned)]
    (when (and (= :checked (:status analysis))
               (empty? others) declared (nil? (:fields argument)) (true? (:required argument))
               (= [owner []] (first (:address argument))) (= [field] (second (:address argument)))
               (= (:name declared) (:name argument)) (= (:type declared) (:type argument))
               (= {(:name argument) (:type argument)} (:args signature))
               (= (:type result) (:return signature))
               (empty? (:effects signature)) (empty? (:call-time-effects signature))
               (empty? (:lambda-params signature))
               (not-any? #(types/type-any? (some-fn types/fn-type? types/marker-type? types/type-var?) %)
                         [(:type argument) (:type result)]))
      signature)))


(defn prepare
  "Compile a reusable value call without changing its stored declaration.
   The caller retains the original frozen snapshot and owns compilation."
  [ctx owner trusted {:keys [target argument returned]} compile-stored]
  (let [declaration (get-in ctx [:fns target])
        input-type (:input-type-fn-id declaration)
        bindings (vals (:bindings ctx))
        references (filterv #(= target (:ref-fn-id %)) bindings)
        calls (set (map :id references))
        [member & others] (filter #(= (name argument) (get-in ctx [:fields (:slot-id %) :name]))
                                  (get-in ctx [:members input-type]))
        field (:slot-id member)]
    (when (and declaration (not= owner target) (nil? (:org-id declaration)) member (empty? others)
               (get-in ctx [:fns returned]) (> (count calls) 1)
               (every? #(= "ref" (:expression-kind %)) references)
               (not-any? #(some #{target} (:parent-ids %)) (vals (:fns ctx)))
               (every? (partial independent-reference? calls field target) bindings))
      (try
        (let [compiled (compile-stored ctx target trusted)]
          (context/call-with-types
            ctx
            (fn []
              (when-let [{:keys [args return execution] :as signature} (checked-interface ctx compiled target field returned)]
                (let [invoke (:invoke compiled)
                      detached-input (random-uuid)
                      record (assoc (get-in ctx [:fns input-type]) :id detached-input)
                      detached-member (assoc member :id (random-uuid) :fn-id detached-input)
                      implementation (fn [thunks runtime]
                                       (invoke (input/record-view (update-vals thunks input/field-cell)) runtime))
                      cut (-> ctx
                              (assoc-in [:fns target] (assoc declaration :parent-ids [] :return-type-fn-id returned
                                                             :input-type-fn-id detached-input))
                              (assoc-in [:fns detached-input] record)
                              (assoc-in [:members detached-input] [detached-member])
                              (update :bindings #(into {} (remove (fn [[_ row]] (= target (:fn-id row)))) %))
                              (assoc :snapshot-id (random-uuid))
                              context/build-context)]
                  {:context cut
                   :trusted (assoc trusted target
                                   {:impl implementation
                                    :signature {:fn-id target :name (keyword (:name declaration)) :args args
                                                :return return :execution execution :effects (:effects signature)}})})))))
        (catch clojure.lang.ExceptionInfo error
          (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
            (throw error)))))))
