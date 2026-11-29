(ns graphden.input.source-query-parameters
  "Match a normalized query's record input to its original positional readers."
  (:require
    [graphden.types.core :as types]))


(defn boundaries
  "Keep the checked request address and the readers from each prepared query."
  [queries]
  (into {}
        (keep (fn [[owner {:keys [request-path request-boundary proof]}]]
                (let [{[scope field] :address :keys [completion-type whole-bindable?]} request-boundary
                      {:keys [reads request-type-id owner-id]} proof
                      requests (set (map :request reads))
                      literals (set (map :param-name reads))]
                  (when (and (= :request (peek request-path)) (= owner (first scope))
                             (vector? (second scope)) (= 1 (count field)) (uuid? (first field))
                             (uuid? owner-id) (uuid? request-type-id) (true? whole-bindable?)
                             (types/record-type? completion-type)
                             (= 3 (count reads) (count requests) (count literals))
                             (every? uuid? requests) (every? uuid? literals))
                    [owner {:address [scope field] :type completion-type
                            :readers requests :literal-readers literals}]))))
        queries))


(defn- matching-query
  [original {[[_ path] field] :address :keys [origin-field-id completion-type]} known]
  (some (fn [depth]
          (let [prefix (subvec path 0 depth)
                id (get-in original [:scopes prefix :fn-id])]
            (when-let [{[[owner relative] projected] :address type :type :as query} (get known id)]
              (when (and (= owner id) (= path (into prefix relative))
                         (= field projected [origin-field-id]) (= type completion-type))
                query))))
        (range (count path) -1 -1)))


(defn- rebase-witness
  [original literal-readers updated-readers witness]
  (when (and witness (= (select-keys original [:parameters :positional :captured])
                        (select-keys witness [:parameters :positional :captured])))
    (assoc witness :positional (zipmap updated-readers (repeat :request))
           :captured (apply dissoc (:captured witness) literal-readers))))


(defn callback-context
  "The certified query consumes the same positional request after its three
   independent readers become one record address. Keep unrelated captures."
  [snapshot original after public-path address row]
  (when-let [known (not-empty (:source-query-parameters snapshot))]
    (when (and (= :handler (peek public-path)) (= [:request] (get-in after [:closures address :parameters])))
      (let [records (filter #(and (= :request (:name %)) (= :input-field (:kind %)))
                            (vals (get-in original [:public-input :routes])))
            donors (mapv #(matching-query original % known) records)
            prior (into #{} (mapcat :readers) donors)
            fields (set (map :origin-field-id records))
            literals (into #{} (mapcat :literal-readers) donors)
            callback (:source-callback-readers snapshot)
            environment (:source-env-callback-readers snapshot)
            slot (first (second address))
            witness (when callback (callback slot (:ref-fn-id row) (:id row) :environment))]
        (when (and (seq records) (every? some? donors) (every? uuid? fields)
                   (= [:request] (:parameters witness)) (= (:positional witness) (zipmap prior (repeat :request))))
          (let [rebase (partial rebase-witness witness literals fields)]
            (cond-> (assoc snapshot :source-callback-readers (fn [& args] (rebase (apply callback args))))
              environment (assoc :source-env-callback-readers (fn [& args] (rebase (apply environment args)))))))))))
