(ns graphden.input.repeated-call
  "Recognize repeated calls to the same checked database program in one frame."
  (:require
    [graphden.input.scoped-program-memo :as scoped]))


(defn- parent
  [[owner path]]
  (when (seq path) [owner (pop path)]))


(defn- scope-chain
  [scope]
  (take-while some? (iterate parent scope)))


(defn- database-programs
  [scopes]
  (into #{} (comp (filter #(= #{:db} (get-in (val %) [:root-entry :effects])))
                  (mapcat (comp scope-chain key))) scopes))


(defn- candidate-groups
  [{:keys [frame-layouts scopes expressions]}]
  (let [db (database-programs scopes)
        invoked (into #{} (keep #(when (= :invoke (:op %)) (:scope %))) (vals expressions))]
    (for [[frame layout] frame-layouts
          [target uses] (group-by #(get-in scopes [% :target-id]) (:scopes layout))
          :when (and target (next uses))
          :let [calls (filterv #(and (db %) (invoked %) (not= target (:base-fn-id (scopes %)))) uses)]
          :when (next calls)]
      [frame calls])))


(defn- program-index
  [plan roots]
  (let [by-scope (group-by (comp first key) (:expressions plan))
        creators (into {} (map (fn [[scope entries]] [scope (mapv key entries)]))
                       (group-by (comp :scope val)
                                 (filter #(#{:invoke :closure} (:op (val %))) (:expressions plan))))
        children (reduce (fn [m scope]
                           (reduce #(update %1 %2 (fnil conj []) scope) m (filter roots (scope-chain scope))))
                         {} (keys (:scopes plan)))]
    {:by-scope by-scope :creators creators :children children}))


(defn- frame-ports
  [closures]
  (into {} (map (fn [{:keys [scope call-sites]}]
                  [scope (into {} (map (juxt :address #(select-keys % [:name :value-path]))) call-sites)]))
        (vals closures)))


(defn- checked
  [analysis plan {:keys [children by-scope creators]} inputs root]
  (let [local (children root)
        scopes (select-keys (:scopes plan) local)]
    (when (every? #(and (contains? #{#{} #{:db}} (get-in % [:root-entry :effects]))
                        (every? #{:db} (:effects %))) (vals scopes))
      (let [nodes (into {} (mapcat by-scope) local)
            closed (into #{} (comp (keep (:closures plan {})) (mapcat :call-sites) (map :address)) (keys nodes))
            supplied (into [] (comp (filter #(= :supplied (:op (val %)))) (map key) (remove closed)) nodes)
            external (into #{} (comp (mapcat (juxt :source :default-source)) (filter some?)
                                     (remove #(contains? scopes (first %)))) (vals nodes))]
        (when (and (or (seq external) (seq supplied)) (every? inputs supplied))
          (when-let [program (scoped/program analysis (assoc plan :scopes scopes :expressions nodes)
                                             root external creators (constantly true))]
            [program (into {} (map (fn [[[_ path] fields :as address]]
                                     [[(subvec path (count (second root))) fields] (inputs address)])) supplied)]))))))


(defn groups
  "Only calls in one frame with equal programs, captures and parameter paths
   share an identity. A fresh runtime frame supplies the other half of the key."
  [plan analysis]
  (let [candidates (seq (candidate-groups plan))]
    (when candidates
      (let [index (program-index plan (into #{} (mapcat second) candidates))
            ports (frame-ports (:closures plan))]
        (reduce (fn [result [frame calls]]
                  (let [program #(checked analysis plan index (get ports frame {}) %)]
                    (reduce (fn [result [code matches]]
                              (if (and code (next matches))
                                (into result (zipmap matches (repeat (Object.))))
                                result))
                            result (group-by program calls))))
                {} candidates)))))
