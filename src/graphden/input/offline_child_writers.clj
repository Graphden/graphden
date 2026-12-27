(ns graphden.input.offline-child-writers
  "Check branch-only writers against the inherited graph visible to their caller."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private mapper (ids/fn-id "core.hof" :map))


(defn- branch-owner
  [{:keys [histories root target]} {:keys [id code]}]
  (let [owner (case code
                :cross-reference-input (:fn-id (first (get-in histories [:binding id])))
                :rename-projection-required id
                nil)
        [birth & more] (get-in histories [:fn owner])
        child (:branch-id birth)]
    (when (and owner child (not= child root) (empty? more) (not (get-in target [:fns owner]))
               (revisions/single-root-event child [birth]))
      [child owner])))


(defn- verified-writer
  [{:keys [histories projected origins]} child graph target owner id]
  (let [row (get-in target [:by-id id])
        old (revisions/single-root-event child (get-in histories [:binding id]))
        current (revisions/single-root-event child (projected id))
        field (:slot-id old)
        live (get-in graph [:binding-by-fn-slot [owner field]])]
    (paths/prove! (and old current row live (= owner (:fn-id old))
                       (= id (:binding-id old) (:id live) (origins [[owner []] [field]]))
                       (migration/same-edn? current (migration/path-binding {} old true))
                       (migration/same-edn? row (migration/path-binding {} live false))))
    [row current]))


(defn- map-frame
  "An archived map bound its collection with the getter's coll identity.
   Require a single original read of the getter alias through that exact edge."
  [{:keys [origins projected] :as ctx} child graph target owner id]
  (let [[row stamp] (verified-writer ctx child graph target owner id)
        getter (:ref-fn-id row)
        old [(ids/slot-id lookup :coll)]
        coll [(ids/slot-id mapper :coll)]
        entry (paths/one (surface/public-free-entries owner graph))
        k (:ext-name entry)
        port [(:slot-id entry)]
        reader (paths/one (:readers (routes/supplied-reader-ownership graph owner k)))
        source (paths/one (filter #(= old (:target-path %)) (get-in target [:bindings getter])))
        event (revisions/single-root-event child (projected (:id source)))
        label {:id (migration/derived-id :branch-map-port id port) :fn-id owner :scope-path [id]
               :target-path port :value-present false :public-root true :public-name (name k)}]
    (paths/prove! (and (= [mapper] (get-in target [:fns owner :parent-ids]))
                       (= [lookup] (get-in target [:fns getter :parent-ids]))
                       (= "ref" (:expression-kind row)) (= old (:target-path row))
                       (= [id] (:uses reader)) (= port [(:slot-id reader)] (:projection-path source))
                       (= "projection" (:expression-kind source)) (= [] (:scope-path source) (:projection-scope-path source))
                       event (= (:created-at stamp) (:created-at event))
                       (not (origins [[owner []] coll])) (not (origins [[owner [id]] port]))
                       (not (projected (:id label)))))
    {:owner owner :edits {id {:target-path coll}} :routes [label] :events [stamp]
     :adapter-stamps {(:id label) stamp}}))


(defn- closed-alias!
  "No extra projection is needed when the parent already forwards the
   child's only literal to its only renamed input."
  [{:keys [root projected] :as ctx} child graph target owner]
  (let [parent (paths/one (get-in target [:fns owner :parent-ids]))
        input (get-in target [:fns owner :input-type-fn-id])
        renamed (paths/one (filter :source-slot-id (map #(get-in target [:fields (:slot-id %)]) (get-in target [:members input]))))
        id (:id (paths/one (get-in target [:bindings owner])))
        [writer stamp] (verified-writer ctx child graph target owner id)
        edge (paths/one (filter #(= [(:id renamed)] (:target-path %)) (get-in target [:bindings parent])))
        earlier (revisions/single-root-event root (projected (:id edge)))]
    (paths/prove! (and earlier (neg? (compare (:created-at earlier) (:created-at stamp)))
                       (= "projection" (:expression-kind edge)) (= [] (:scope-path edge) (:projection-scope-path edge))
                       (= [(:source-slot-id renamed)] (:projection-path edge) (:target-path writer))
                       (= "value" (:expression-kind writer)) (empty? (surface/public-free-entries owner graph))))))


(defn- replay-child
  [{:keys [root source] :as ctx} plan {:keys [install analyze add-frame]} [child pairs]]
  (if-let [{:keys [graph structured]} (revisions/child-views source plan root child)]
    (let [target (ordinary/index-target structured {})
          frames (into [] (keep (fn [[owner issue]]
                                  (if (= :rename-projection-required (:code issue))
                                    (do (closed-alias! ctx child graph target owner) nil)
                                    (map-frame ctx child graph target owner (:id issue))))) pairs)
          trial (reduce add-frame target frames)]
      (doseq [[owner issue] pairs]
        (let [a (analyze trial owner)
              fields (get-in a [:public-input :root :fields])]
          (paths/prove! (and (= :checked (:status a))
                             (= (mapv :ext-name (surface/public-free-entries owner graph)) (mapv :name fields))
                             (or (empty? fields)
                                 (= [[owner [(:id issue)]] [(:slot-id (first (surface/public-free-entries owner graph)))]]
                                    (get-in a [:public-input :routes [(:name (first fields))] :address])))))))
      (if (seq frames)
        (install target plan frames (map second pairs))
        (update plan :exceptions #(filterv (complement (set (map second pairs))) %))))
    plan))


(defn installed
  [ctx plan ops]
  (let [pending (reduce (fn [groups issue]
                          (if-let [[child owner] (branch-owner ctx issue)]
                            (update groups child (fnil conj []) [owner issue])
                            groups)) (sorted-map) (:exceptions plan))]
    (reduce (fn [prior group]
              (try (replay-child ctx prior ops group)
                   (catch clojure.lang.ExceptionInfo e
                     (if (= ::paths/unsupported (:type (ex-data e))) prior (throw e)))))
            plan pending)))
