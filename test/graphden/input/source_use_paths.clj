(ns graphden.input.source-use-paths
  "Relate checked value-use paths to original source edges."
  (:require
    [graphden.executor.compile.lookups :as lookups]
    [graphden.input.list-builder :as builder]))


(defn original-value-uses
  "Remove only independently checked list fragments and replayed scoped
   initializer edges. The untouched prefix below start-depth is a caller's
   separately authenticated entry edge. Missing evidence retains an ordinary
   physical edge; it cannot then match an original path without that edge."
  [context graph [root prefix] start-depth]
  (when (and (uuid? root) (= root (:fn-id graph) (get-in graph [:scopes [] :fn-id])) (vector? prefix)
             (every? uuid? prefix) (nat-int? start-depth) (<= start-depth (count prefix))
             (get-in graph [:scopes prefix]))
    (loop [p prefix result ()]
      (if (= start-depth (count p))
        (vec result)
        (let [k (peek p) child (get-in graph [:scopes p :fn-id])
              fragment (get-in context [:source-list-fragments child])
              [edge & more] (filter #(= [root p] (:to %)) (:dependencies graph))
              scoped (get-in context [:source-scoped-references k])
              {:keys [row address]} scoped
              path (:scope-path row)
              n (- (count p) (count path) 1)
              origin (when (and (seq path) (<= start-depth n)) (subvec p 0 n))]
          (when (and edge (empty? more) (= k (:binding-id edge)) (= :value (:mode edge)))
            (cond
              (and origin (= (:fn-id row) (get-in graph [:scopes origin :fn-id]))
                   (= path (subvec p n (dec (count p)))) (= k (:id row))
                   (= row (get-in context [:bindings k]))
                   (= address [[(:fn-id row) path] (:target-path row)])
                   (= child (:ref-fn-id row)))
              (recur origin (conj result k))
              scoped nil
              (nil? fragment) (recur (pop p) (conj result k))
              (and (= child (:builder-id fragment)) (= k (:binding-id fragment))
                   (= (builder/origin (:owner-id fragment) (:target-id fragment))
                      (select-keys fragment [:owner-id :target-id :binding-id :builder-id :tail-id])))
              (recur (pop p) result))))))))


(defn reader-addresses
  "Resolve every original reader once, preserving its nominal consumer and
   slot. Ambiguous or incomplete source-to-checked correspondence is rejected."
  [context graph owner readers]
  (let [routes (vals (get-in graph [:public-input :routes]))
        matches (mapv (fn [{:keys [uses slot-id fn-id]}]
                        (let [[one & more] (filter (fn [{[[root path] fields] :address}]
                                                     (and (= owner root) (= [slot-id] fields)
                                                          (= fn-id (get-in graph [:scopes path :fn-id]))
                                                          (= uses (original-value-uses context graph [root path] 0)))) routes)]
                          (when (and one (empty? more)) (:address one)))) readers)]
    (when (and (seq readers) (every? some? matches) (= (count readers) (count (set matches))))
      (set matches))))


(defn- original-scoped-owner?
  [context node entry row]
  (let [declaration (:fn-id row)
        actual (:fn-id node)]
    (or (= declaration actual)
        (when (and (uuid? declaration) (= declaration (:origin-fn-id entry)) (some #{declaration} (:declaration-order node))
                   (= (:id row) (:binding-id entry)) (= {:kind :ref :fn-id (:ref-fn-id row)} (:expression entry)))
          (when-let [index (some-> (:source-origin-cells context) deref)]
            (let [[slot :as fields] (:target-path row)
                  graph (:graph index)
                  original (get-in graph [:binding-by-fn-slot [declaration slot]])]
              (and (:complete? index) (= fields [slot]) (uuid? slot) (uuid? (:id row))
                   (= [declaration slot (:id row) (:ref-fn-id row)] ((juxt :fn-id :slot-id :id :ref-fn-id) original))
                   (= original (lookups/closest-binding-for-slot actual slot graph)))))))))


(defn original-reader-context
  "Relate value and callback boundaries to one independently traced original
   reader. Callback identities come from that original trace, not names or
   equality of physical slots. Existing value-only normalization stays strict."
  [context graph [root prefix] expected-callbacks]
  (when (and (= root (:fn-id graph) (get-in graph [:scopes [] :fn-id]))
             (vector? prefix) (every? uuid? prefix) (<= (count prefix) 64)
             (vector? expected-callbacks) (get-in graph [:scopes prefix]))
    (loop [path prefix result () callbacks (seq (reverse expected-callbacks))]
      (if (empty? path)
        (when-not callbacks {:uses (vec result) :callbacks expected-callbacks})
        (let [id (peek path)
              parent (pop path)
              child (get-in graph [:scopes path :fn-id])
              [edge & more] (filter #(= [root path] (:to %)) (:dependencies graph))
              edge-address (:from edge)
              entry (get-in graph [:scopes parent :bindings edge-address])
              fragment (get-in context [:source-list-fragments child])
              scoped (get-in context [:source-scoped-references id])
              {:keys [row address]} scoped
              scope (:scope-path row)
              n (- (count path) (count scope) 1)
              origin (when (and (seq scope) (<= 0 n)) (subvec path 0 n))]
          (when (and edge (empty? more) (= id (:binding-id edge))
                     (= (:from edge) [[root parent] (second (:from edge))]))
            (case (:mode edge)
              :graph-callable
              (let [fields (second (:from edge))
                    expected (first callbacks)
                    owners (set [(get-in graph [:scopes parent :fn-id]) (:origin-fn-id entry)])
                    matched (some #(when (= expected [% (first fields) child id]) %) owners)]
                (when (and (= 1 (count fields)) matched
                           (= id (:binding-id entry)) (= child (get-in entry [:expression :fn-id]))
                           (= :ref (get-in entry [:expression :kind]))
                           (map? (get-in graph [:closures (:from edge)])) (not fragment) (not scoped))
                  (recur parent (conj result id) (next callbacks))))
              (:value :callable-producer)
              (cond
                (and origin (original-scoped-owner? context (get-in graph [:scopes origin]) entry row)
                     (= scope (subvec path n (dec (count path)))) (= id (:id row))
                     (= row (get-in context [:bindings id]))
                     (= address [[(:fn-id row) scope] (:target-path row)])
                     (= child (:ref-fn-id row)))
                (recur origin (conj result id) callbacks)
                scoped nil
                (nil? fragment) (recur parent (conj result id) callbacks)
                (and (= child (:builder-id fragment)) (= id (:binding-id fragment))
                     (= (builder/origin (:owner-id fragment) (:target-id fragment))
                        (select-keys fragment [:owner-id :target-id :binding-id :builder-id :tail-id])))
                (recur parent result callbacks))
              nil)))))))
