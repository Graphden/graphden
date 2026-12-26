(ns graphden.input.offline-reader-paths
  "Recover original reader paths through installed aliases."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.source-env-routes :as routes]))


(defn prove!
  [ok]
  (when-not ok (throw (ex-info "Unverified original reader" {:type ::unsupported}))))


(defn one
  [xs]
  (prove! (= 1 (count xs))) (first xs))


(defn alias-source
  "Find a projection already installed by an inner declaration, then
   follow it to its original source. Never traverse the owner's own row."
  [{:keys [bindings by-id]} address]
  (loop [[via target :as at] address seen #{}]
    (prove! (and (not (seen at)) (<= (count via) 64)))
    (let [matches (for [n (range 1 (inc (count via)))
                        :let [owner (:ref-fn-id (by-id (nth via (dec n))))]
                        row (bindings owner)
                        :when (and (= target (:target-path row)) (= (subvec via n) (:scope-path row)))]
                    [n row])]
      (if (seq matches)
        (let [[n row] (one matches)]
          (prove! (and (= "projection" (:expression-kind row)) (empty? (:projection-scope-path row))))
          (recur [(into (subvec via 0 n) (:projection-scope-path row)) (:projection-path row)] (conj seen at)))
        at))))


(defn slot
  [t id name]
  (one (for [{:keys [slot-id]} (get-in t [:members (get-in t [:fns id :input-type-fn-id])])
             :when (= name (get-in t [:fields slot-id :name]))] slot-id)))


(defn local-row
  [t owner target]
  (one (filter #(and (= [] (:scope-path %)) (= [target] (:target-path %))) (get-in t [:bindings owner]))))


(defn original-reads
  [graph row]
  (let [owner (:fn-id row)
        old (get-in graph [:binding-by-fn-slot [owner (first (:target-path row))]])
        trace (if (:value-present row)
                (routes/literal-reader-index graph owner old)
                (routes/reference-reader-index graph owner old {}))]
    (prove! (and (= (:id row) (:id old)) (:complete? trace)
                 (= (:ref-fn-id row) (:ref-fn-id old))
                 (migration/same-edn? (:value row) (:value old))))
    (mapcat val (:readers-by-origin trace))))


(defn project
  [owner source [via target]]
  (prove! (seq via))
  {:id (migration/derived-id :inherited-reader owner via target)
   :fn-id owner :scope-path via :target-path target :expression-kind "projection"
   :projection-scope-path [] :projection-path [source] :value-present false})


(defn terminal
  "Follow checked projections from an archived physical read to its public source."
  [links uses id {:keys [slot-id] :as reader}]
  (let [[via path] (scoped/replay-address uses [(:uses reader) [slot-id]])]
    (loop [at [[id via] path] seen #{}]
      (prove! (not (seen at)))
      (if-let [next-address (links at)]
        (recur next-address (conj seen at))
        at))))


(defn reader-port
  "A reader inside a checked helper may have several ancestors with the same
   argument. Only the innermost exposed port supplies this occurrence."
  [lists layout label {:keys [uses slot-id]}]
  (let [[via path] (scoped/replay-address lists [uses [slot-id]])]
    (some (fn [n]
            (let [prefix (subvec via 0 n)
                  matches (for [[[scope field :as address] k] layout
                                :when (and (= k label) (= prefix scope)
                                           (or (< n (count via)) (= path field)))]
                            address)]
              (when (= 1 (count matches)) (first matches))))
          (range (count via) 0 -1))))
