(ns graphden.input.source-direct-writers
  "Offline structural evidence for complete value-cell proposals."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.variables :as variables]
    [graphden.types.core :as types]))


(defn dominated-reads?
  "Named value callers can carry ambient inputs. The unique original writer
   must set each physical reader key, even when an ambient name is present."
  [{:keys [initializers reads]}]
  (every? (fn [{:keys [origin reader]}]
            (let [[one & more] (get initializers origin)]
              (and (= :writer (:kind origin)) one (empty? more)
                   (some #{(:slot-id reader)} (:route-ids one)))))
          reads))


(defn original-contracts
  "Resolve every original occurrence against its independently checked donor.
   A frame is identified by its complete physical use path, including a writer
   UUID for a delayed initializer. No omitted owner return type is inferred."
  [owner {:keys [graph original-frames complete?]} checked-donor]
  (when (and complete? (seq original-frames)
             (every? (fn [[_ _ callbacks]] (empty? callbacks)) original-frames))
    (let [owners (set (map first original-frames))
          donors (into {} (map (fn [id]
                                 (let [base (:id (lookups/root-fn id (:fn-map graph) graph))
                                       target (if (= id owner) base id)
                                       node (when (and (uuid? base) (not= owner target))
                                              (get-in (checked-donor target) [:scopes []]))
                                       signature (:signature-source node)]
                                   [id (when (and (= base (:base-fn-id signature) (get-in signature [:root-entry :fn-id]))
                                                  (map? (:argument-paths signature)))
                                         (select-keys node [:signature :signature-source]))]))) owners)]
      (when (and (= (count (set (map second original-frames))) (count original-frames))
                 (every? some? (vals donors)))
        {:frames (into {} (map (fn [[id uses]] [uses id])) original-frames)
         :contracts (update-vals donors :signature-source)
         :donor-signatures (update-vals (dissoc donors owner) :signature)}))))


(defn- matches-frames?
  [frames scopes]
  (= frames (into {} (map (fn [[path scope]] [path (:fn-id scope)])) scopes)))


(defn original-structure?
  "Every retained edge in the structural view must be an original value call.
   Only descendants of the omitted physical writer roots may be absent."
  [{:keys [frames]} snapshot-id owner writer-ids structure]
  (let [retained (into {} (remove (fn [[uses]] (contains? writer-ids (first uses)))) frames)]
    (and (= owner (:fn-id structure) (get-in structure [:public-input :fn-id]))
         (= (get-in structure [:public-input :snapshot-id]) snapshot-id)
         (empty? (:diagnostics structure)) (empty? (:closures structure))
         (every? #(= :value (:mode %)) (:dependencies structure))
         (matches-frames? retained (:scopes structure)))))


(defn complete?
  [{:keys [frames contracts]} graph]
  (and (= :checked (:status graph)) (empty? (:diagnostics graph))
       (every? true? ((juxt :recursive-availability :type-checker :signatures) (:coverage graph)))
       (empty? (:closures graph)) (every? #(= :value (:mode %)) (:dependencies graph))
       (matches-frames? frames (:scopes graph))
       (every? (fn [[_ {:keys [fn-id signature-source]}]]
                 (= signature-source (get contracts fn-id))) (:scopes graph))))


(defn- native-port
  [{:keys [argument-paths root-entry]} path]
  (let [[one & more] (for [[name address] argument-paths :when (= path address)] name)]
    (when (and one (empty? more)) (get-in root-entry [:args one]))))


(defn- closed-type?
  [type]
  (and type (not (types/type-any? #(or (= :any %) (types/type-var? %)) type))))


(defn- return-argument
  [{:keys [root-entry argument-paths]}]
  (let [variable (:return root-entry)
        [arg & more] (for [[name type] (:args root-entry) :when (= type variable)] name)]
    (when (and (types/type-var? variable) (nil? (:return-type-rule root-entry)) arg (empty? more))
      (argument-paths arg))))


(defn- original-value-type
  "Follow checked projections to an original writer or an independently
   typed dependency. A polymorphic result can transport its one matching
   original argument. Other native return rules need a separate proof."
  [{:keys [frames contracts donor-signatures writers]} graph address]
  (loop [[[owner path] _ :as address] address seen #{}]
    (when (and (< (count seen) 128) (not (contains? seen address)))
      (let [node (get-in graph [:scopes path])
            {:keys [binding-id expression reference]} (get-in node [:bindings address])
            target (:fn-id expression)
            child (conj path binding-id)
            writer (get writers address)
            seen (conj seen address)]
        (when (= (:fn-id node) (get frames path))
          (cond
            writer (when (= (:binding-id writer) binding-id) (:type writer))
            (= :projection (:mode reference)) (recur (:source reference) seen)
            (and (= :value (:mode reference)) (= :ref (:kind expression))
                 (= target (get frames child) (get-in graph [:scopes child :fn-id])))
            (let [return (get-in donor-signatures [target :return])
                  argument (return-argument (get contracts target))]
              (if (closed-type? return)
                return
                (when argument (recur [[owner child] argument] seen))))))))))


(defn checked-provisional-read?
  "Discharge a structural-only provisional Any or variable check at an
   unchanged original value edge. The finished graph must solve the original
   field's actual dispatch type and statically prove the resulting closed type."
  [contracts before after {:keys [address id scope path kind trigger expected-type additional-types]}]
  (let [scope-path (second scope)
        target (get-in after [:scopes scope-path :fn-id])
        donor (get-in contracts [:contracts target])
        port (native-port donor path)
        binding #(get-in % [:scopes scope-path :bindings address])
        prior (binding before)
        current (binding after)
        mode (get-in current [:reference :mode])
        proof (get-in after [:scopes scope-path :proofs address])
        actual (get-in current [:reference :actual-type])
        expected (:expected-type current)
        dispatch (:dispatch-type prior)
        facts [:binding-id :expression :origin-fn-id :dispatch-type]]
    (and (= [:value-type :field-read] [kind trigger]) (= [address kind trigger] id)
         (= [scope path] address) (empty? additional-types)
         (= expected-type (:expected-type prior)) (or (= :any expected-type) (types/type-var? expected-type))
         (uuid? (:binding-id prior)) (= (select-keys prior facts) (select-keys current facts))
         (#{:projection :value} mode) (= mode (get-in prior [:reference :mode]))
         (= (get-in prior [:reference :source]) (get-in current [:reference :source]))
         (= :checked (:status proof)) (nil? (:reason proof))
         (or (= :any port) (types/type-var? port))
         (= dispatch (variables/type-in-scope scope port))
         (= actual (original-value-type contracts after address))
         (= expected (types/resolve (:substitution after) dispatch))
         (closed-type? actual) expected
         (not (types/type-any? types/type-var? expected))
         (types/subtype? actual expected))))
