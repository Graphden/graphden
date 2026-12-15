(ns graphden.input.registry-import-memo
  "Keep the checked Registry import result in its owning Ring invocation."
  (:require
    [graphden.input.list-read-domain :as domain]
    [graphden.input.scoped-program-memo :as scoped]
    [graphden.packages.owned :as owned]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private route (registry :api-import-graph))
(def ^:private method (registry :_import-graph-handler))
(def ^:private import-result (registry :_import-applied))
(def ^:private create-branch (registry :_create-request-branch))
(def ^:private create-owned (registry :create-owned-branch!))


(def ^:private verified-adoption (registry :_adopt-verified-bundle-identities!))


(def ^:private database-programs
  ;; Exactly one writer generation per request. A union of the two sets
  ;; would also admit a program that performs adoption twice.
  (let [common (into #{(ids/fn-id "storage.branches" :sync-fn-defs-branch!)}
                     (map registry) [:branch-by-name :_create-request-branch :prune-bundle-scope!])]
    #{(conj common (registry :adopt-bundle-identities!)) (conj common verified-adoption)}))


(def ^:private indirect (into #{} (map (partial ids/fn-id "core.system")) [:call :invoke]))


(defn- inside?
  [[root prefix] [owner path]]
  (and (= owner root) (<= (count prefix) (count path)) (= prefix (subvec path 0 (count prefix)))))


(defn- branch-create?
  [analysis scopes scope]
  (let [{source :signature-source :keys [declaration-order]} (get-in analysis [:scopes (second scope)])
        compiled (scopes scope)
        fields {:branch-name [(ids/slot-id create-owned :branch-name)]
                :write-policy [(ids/slot-id create-branch :write-policy)]}
        nullable-text [:union :null :text]
        abi (juxt :root-entry :base-fn-id :argument-paths)]
    (and (some #{create-owned} declaration-order) (= fields (:argument-paths source))
         (= (abi source) (abi compiled))
         (domain/native-source? (assoc-in source [:argument-paths :branch-name] [(ids/slot-id create-branch :branch-name)])
                                create-branch {:branch-name nullable-text :write-policy nullable-text}
                                [:map :keyword :any] #{:db}))))


(defn- authorized-program?
  [analysis scopes local]
  (let [db (filter #(= #{:db} (get-in scopes [% :root-entry :effects])) local)]
    (and (contains? database-programs (into #{} (map #(get-in scopes [% :base-fn-id])) db))
         (not-any? #(indirect (get-in scopes [% :base-fn-id])) local)
         (every? #(contains? #{#{} #{:db}} (get-in scopes [% :root-entry :effects])) local)
         (every? (fn [scope]
                   (let [{:keys [fn-id args return]} (get-in scopes [scope :root-entry])]
                     (cond
                       (= create-branch fn-id) (branch-create? analysis scopes scope)
                       (= verified-adoption fn-id)
                       (domain/native? analysis scopes scope verified-adoption
                                       {:branch-id :uuid :fn-defs [:list [:map :keyword :any]]
                                        :source-fn-defs [:list [:map :keyword :any]]}
                                       [:list :text] #{:db})
                       :else (domain/native? analysis scopes scope fn-id args return #{:db})))) db))))


(defn- request-ports
  [{:keys [closures expressions]}]
  (let [[handler & others] (keep (fn [[at closure]]
                                   (when (= [:closure method (:scope closure)]
                                            ((juxt :op :target-id :scope) (expressions at)))
                                     closure)) closures)
        {:keys [scope parameters call-sites external-captures]} handler]
    (when (and (empty? others) (= [:request] parameters) (seq call-sites) (empty? external-captures)
               (every? (fn [{:keys [address name value-path]}]
                         (and (= :request name) (empty? value-path) (= :supplied (:op (expressions address)))
                              (inside? scope (first address)))) call-sites))
      [scope (into #{} (map :address) call-sites)])))


(defn- supplied-only-by-request-and-local-closures?
  [{:keys [expressions closures]} scope ports]
  (let [sources (into ports (comp (filter #(inside? scope (:scope %))) (mapcat :call-sites) (map :address))
                      (vals closures))]
    (not-any? (fn [[address expr]]
                (and (inside? scope (first address)) (= :supplied (:op expr)) (not (sources address))))
              expressions)))


(defn operations-for-request
  "Reuse the checked import for the branch-result guard and the success body."
  [{:keys [expressions scopes] :as plan} analysis]
  (when (and (= route (:fn-id analysis)) (every? owned/owned-fn-id? [route method import-result]))
    (let [calls (filter #(contains? #{:invoke :closure} (:op (val %))) expressions)
          [test response & others] (keep (fn [[_ {:keys [op target-id scope]}]]
                                           (when (= [:invoke import-result] [op target-id]) scope)) calls)]
      (when (and test response (empty? others))
        (let [[frame ports] (request-ports plan)
              creators (update-vals (group-by (comp :scope val) calls) #(mapv key %))
              program #(scoped/program analysis plan % #{} creators (partial authorized-program? analysis scopes))
              checked? (and frame (inside? frame test) (inside? frame response)
                            (every? #(supplied-only-by-request-and-local-closures? plan % ports) [test response]))]
          (when-not (and checked? (when-let [before (program test)] (= before (program response))))
            (throw (ex-info "The Registry import must share its result within the request"
                            {:type :input/compile-rejected :code :registry-import-sharing-required :fn-id route})))
          (let [key [(first (sort ports)) (Object.)]]
            {test key response key}))))))
