(ns graphden.input.source-mapped-reader
  "Replay a generic native map whose renamed callback is bound by a legacy environment writer."
  (:require
    [graphden.input.source-mapped-captures :as captures]
    [graphden.input.source-read-checks :as reads]
    [graphden.packages.records.ids :as ids]
    [graphden.types.core :as types]))


(defn native-map-ports
  "Return the exact operand addresses of a frozen native map invocation."
  [graph scope]
  (let [{:keys [base-fn-id root-entry argument-paths]} (get-in graph [:scopes (second scope) :signature-source])
        mapper (ids/fn-id "core.hof" :map)]
    (when (and (= mapper base-fn-id (:fn-id root-entry))
               (= '{:func [:fn {:item a} b :any :unknown] :coll [:union :null [:list a]]} (:args root-entry))
               (= '[:list b] (:return root-entry))
               (= {:func [(ids/slot-id mapper :func)] :coll [(ids/slot-id mapper :coll)]} argument-paths))
      (update-vals argument-paths #(vector scope %)))))


(defn specialized-route?
  [graph arg address scoped route]
  (let [native (:func (native-map-ports graph (first address)))
        binding (reads/binding-at graph native)]
    (and native scoped (= :ref (first (:expression arg))) (empty? (:policy arg))
         (= :projection (get-in binding [:reference :mode])) (= address (get-in binding [:reference :source]))
         (= (:completion-type route) (:expected-type binding) (get-in binding [:reference :actual-type])
            (types/resolve (:substitution graph) scoped)))))


(defn- checked-call-sites?
  [snapshot after {:keys [address row]} original]
  (let [[scope [slot]] address
        target (:ref-fn-id row)
        target-path (conj (second scope) (:id row))
        installed (reads/binding-at after address)
        {:keys [parameters call-sites captures external-captures callable-type]} (get-in after [:closures address])
        witness (when-let [readers (:source-env-callback-readers snapshot)] (readers slot target (:id row)))
        sites (into {} (map (fn [{[_ [field]] :target parameter :parameter}] [field parameter])) call-sites)]
    (and (= :graph-callable (get-in installed [:reference :mode])) (= (:id row) (:binding-id installed))
         (= {:kind :ref :fn-id target} (:expression installed))
         (= [] captures)
         (if (or (seq external-captures) (seq (:captured witness)))
           (and original (captures/original-routes? snapshot original after [(first scope) target-path] witness (get-in after [:closures address])))
           (= (count sites) (count call-sites)))
         (= parameters (:parameters witness)) (= 1 (count parameters))
         (seq call-sites) (= sites (:positional witness))
         (every? (fn [{[[owner path] fields] :target :keys [value-path]}]
                   (and (= [] value-path) (= 1 (count fields)) (= owner (first scope))
                        (<= (count target-path) (count path)) (= target-path (subvec path 0 (count target-path)))))
                 call-sites)
         (= callable-type (get-in installed [:reference :callable-type])))))


(defn discharged
  "Verify the two reads refined by this exact closed callback. Preserve all other obligations."
  [snapshot independent before after {:keys [address public-path] :as certificate}]
  (let [[scope] address
        {:keys [func coll]} (native-map-ports after scope)
        prior (reads/binding-at before func)
        current (reads/binding-at after func)
        required (:expected-type current)
        original (:expected-type prior)
        item (when (types/fn-type? required) (get (types/fn-args required) :item))
        result (when (types/fn-type? required) (types/fn-ret required))
        checks (into {} (map (juxt :address identity)) (:obligations before))
        kept [:binding-id :origin-fn-id :expression]]
    (when (and func (= (native-map-ports before scope) (native-map-ports after scope))
               (checked-call-sites? snapshot after certificate (when (seq (get-in after [:closures address :external-captures])) (independent)))
               (= address (get-in prior [:reference :source]) (get-in current [:reference :source]))
               (= :projection (get-in prior [:reference :mode]) (get-in current [:reference :mode]))
               (= (select-keys prior kept) (select-keys current kept))
               (= original (get-in before [:public-input :routes public-path :completion-type]) (get-in prior [:reference :actual-type]))
               (= original [:fn {:item item} :any :any :unknown]) (= required [:fn {:item item} result :any :unknown])
               (let [operand (reads/binding-at after coll)]
                 (or (= [:list item] (:expected-type operand))
                     (and (= [:union :null [:list item]] (:expected-type operand))
                          (= :projection (get-in operand [:reference :mode]))
                          (= [:list item] (get-in operand [:reference :actual-type])))))
               (= [item] (vec (vals (types/fn-args (get-in after [:closures address :callable-type])))))
               (= result (types/fn-ret (get-in after [:closures address :callable-type])))
               (not (types/type-any? types/type-var? required))
               (= required (get-in current [:reference :actual-type]))
               (= :checked (get-in after [:proofs func :status])))
      (let [parent (:from (first (filter #(= scope (:to %)) (:dependencies after))))
            old (reads/binding-at before parent)
            new (reads/binding-at after parent)]
        (keep (fn [[ad expected]]
                (let [check (get checks ad)]
                  (when (and (reads/field-read? check) (empty? (:additional-types check))
                             (= :deferred (get-in before [:proofs ad :status]))
                             (= :checked (get-in after [:proofs ad :status])) (= expected (:expected-type check)))
                    check)))
              (cond-> [[func original]]
                (and (= scope (reads/value-use before after parent)) (= (select-keys old kept) (select-keys new kept))
                     (= [:list :any] (:expected-type old) (:expected-type new) (get-in old [:reference :actual-type]))
                     (= [:list result] (get-in new [:reference :actual-type]) (get-in after [:scopes (second scope) :signature :return])))
                (conj [parent [:list :any]])))))))
