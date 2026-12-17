(ns graphden.input.source-original-operands
  "Type a native read at its complete original evaluation frame."
  (:require
    [clojure.set :as set]
    [graphden.executor.compile.bindings :as bindings]
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.descriptor :as descriptor]
    [graphden.input.source-env-routes :as routes]
    [graphden.input.source-read-checks :as reads]
    [graphden.input.variables :as variables]
    [graphden.types.check :as check]
    [graphden.types.core :as types]))


(defn- exactly-one
  [xs]
  (let [[one & more] xs]
    (when-not (seq more) one)))


(defn- original-native
  [graph roots fid]
  (when-let [native (:id (lookups/root-fn fid (:fn-map graph) graph))]
    (let [entry (get roots native)
          raw (get-in graph [:fn-map native])
          {:keys [return-type-id arguments]} (:physical-abi entry)
          slots (lookups/root-slots fid graph)]
      (when (and (uuid? native) (= native (:fn-id entry)) (uuid? return-type-id) (= return-type-id (:return-type-fn-id raw))
                 (= (count slots) (count arguments) (count (:args entry)))
                 (= (set (keys arguments)) (set (keys (:args entry))))
                 (every? (fn [{:keys [id name type-fn-id]}]
                           (= [id type-fn-id] ((juxt :field-id :type-id) (get arguments (keyword name))))) slots))
        entry))))


(defn- writer-result
  [index native origin declaration]
  (let [graph (:graph index)
        row (:binding declaration)
        id (:id row)
        producer (:ref-fn-id row)
        path (conj (:uses origin) id)
        entry (native producer)
        return (:return entry)
        declared (get-in entry [:physical-abi :return-type-id])
        invocation (exactly-one (get-in index [:invocations origin]))]
    (when (and (= :ref (:writer-kind origin)) (= :value (:mode declaration))
               (= :deferred (:transport origin)) (= id (:binding-id origin)) (uuid? producer)
               (nil? (:type-override-fn-id row)) (= producer (get-in declaration [:writer :ref-id]))
               (= {:fn-id (:fn-id origin) :uses (:uses origin) :callbacks (:callbacks origin)} (:declaration-frame declaration))
               (= {:fn-id producer :uses path :callbacks (:callbacks origin)} (:frame invocation))
               (= :captured-value (:evaluation invocation)) (contains? (:original-frames index) [producer path (:callbacks origin)])
               (every? #(let [override (get-in graph [:fn-map % :return-type-fn-id])]
                          (or (nil? override) (= declared override)))
                       (lookups/inheritance-chain* producer graph))
               return (nil? (:return-type-rule entry)) (not (types/type-any? types/type-var? return)))
      {:base (:fn-id entry) :return return})))


(defn- value-binders
  [type]
  (let [found (volatile! #{})]
    (types/freshen-with type (fn [kind x] (when (= :value kind) (vswap! found conj x)) x))
    @found))


(defn- original-read
  [index native origins reader slot]
  (let [graph (:graph index)
        {:keys [fn-id uses callbacks]} reader
        entry (native fn-id)
        port (exactly-one (filter #(= slot (:slot-id %)) (bindings/collect-bindings fn-id graph)))
        binding (get-in entry [:physical-abi :arguments (:base-name port)])
        expected (get-in entry [:args (:base-name port)])
        {:keys [origin]} (exactly-one (get @origins reader))
        init (exactly-one (get-in index [:initializers origin]))
        result (when init (writer-result index native origin init))]
    (when (and (:complete? index) (= :writer (:kind origin)) (= (:owner index) (:fn-id origin)) (= [] (:uses origin) (:callbacks origin))
               (contains? (:original-frames index) [fn-id uses callbacks]) (= :free (:kind port))
               (= slot (:field-id binding)) (= (:name reader) (:ext-name port))
               (= (:slot-id reader) (lookups/effective-reader-slot-id fn-id slot graph))
               (some #{(:slot-id reader)} (:route-ids init)) result expected
               (empty? (set/intersection (value-binders expected)
                                         (into #{} (mapcat value-binders) (vals (dissoc (:args entry) (:base-name port))))))
               (routes/writer-at-native-read? index (:binding-id origin) reader))
      {:id (:binding-id origin) :target (get-in init [:binding :ref-fn-id]) :native (:fn-id entry)
       :name (:base-name port) :dispatch expected :return (:return result) :producer-base (:base result)})))


(defn original-reader
  [index roots]
  (let [origins (delay (group-by :reader (:reads index)))
        native (memoize (partial original-native (:graph index) roots))]
    (memoize (partial original-read index native origins))))


(defn retained-read?
  "Independent of the omitted owner's substitution. The V1 compiler operand
   identifies the exact physical writer, native field and original result.
   Recheck that declared field, then match the ordinary V2 read in full."
  [original before after readers prior replacement]
  (let [{:keys [address scope path]} prior
        old (reads/binding-at before address)
        port (reads/binding-at after address)
        from (get-in port [:reference :source])
        certificate (get readers from)
        reader (:original-reader certificate)
        facts (when (and reader (= 1 (count path)) (reads/field-read? prior) replacement) (original reader (first path)))
        writer (::reads/owner-writer certificate)
        allocation [[(:fn-id after) []] (:target-path writer)]
        projected (reads/binding-at after from)
        initializer (reads/binding-at after allocation)
        installed (get-in after [:scopes (second scope)])
        old-node (get-in before [:scopes (second scope)])
        native (:signature-source installed)
        produced (get-in after [:scopes [(:id writer)]])
        scoped (when facts (variables/type-in-scope scope (:dispatch facts)))
        result (:return facts)
        evidence (when (and scoped result)
                   (try (check/check-input-binding {:address address :expected scoped :actual result
                                                    :expression (:expression port) :substitution {}})
                        (catch clojure.lang.ExceptionInfo e
                          (when-not (= :types/check-failed (:type (ex-data e))) (throw e)))))
        solved (when evidence (types/resolve (:substitution evidence) scoped))]
    (and facts replacement (reads/field-read? prior) (empty? (:additional-types prior))
         (= (:fn-id reader) (:fn-id installed) (:fn-id old-node))
         (= (:signature-source old-node) native)
         (= (descriptor/find-node (:declared-contract installed) path) (descriptor/find-node (:declared-contract old-node) path))
         (= (:producer-base facts) (get-in produced [:signature-source :base-fn-id]) (get-in produced [:signature-source :root-entry :fn-id]))
         (= (:target facts) (:fn-id produced))
         (= (second scope) (:uses reader)) (= [] (:callbacks reader))
         (= (:native facts) (:base-fn-id native) (get-in native [:root-entry :fn-id])) (= path (get-in native [:argument-paths (:name facts)]))
         (= (:dispatch facts) (get-in native [:root-entry :args (:name facts)]))
         (= (:id writer) (:id facts) (:binding-id initializer)) (= (:ref-fn-id writer) (:target facts) (get-in initializer [:expression :fn-id]))
         (= :value (get-in initializer [:reference :mode])) (= :ref (get-in initializer [:expression :kind]))
         (= result (get-in initializer [:reference :actual-type]) (get-in projected [:reference :actual-type]))
         (= :projection (get-in projected [:reference :mode])) (= allocation (get-in projected [:reference :source]))
         (= from (:address certificate)) (= from [scope [(:slot-id reader)]])
         (= :projection (get-in port [:reference :mode]) (get-in old [:reference :mode]))
         (= (:expression old) (:expression port)) (= (:binding-id old) (:binding-id port)) (= (:origin-fn-id old) (:origin-fn-id port))
         (= from (get-in old [:reference :source]))
         (= scoped (:dispatch-type old) (:dispatch-type port))
         (= solved (:expected-type port))
         (= result (get-in port [:reference :actual-type]))
         (= :deferred (:status evidence)) (= :runtime-type-obligation (:reason evidence))
         (= (assoc prior :expected-type solved) replacement))))
