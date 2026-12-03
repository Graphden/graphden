(ns graphden.input.source-use-paths
  "Relate checked value-use paths to original source edges."
  (:require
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
