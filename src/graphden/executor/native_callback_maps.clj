(ns graphden.executor.native-callback-maps
  "Compile-time evidence for the key sets supplied by trusted native callbacks."
  (:import
    (java.util
      IdentityHashMap)))


(def ^:dynamic ^IdentityHashMap *implementation-calls* nil)


(defn- resolved-argument
  [form]
  (when (and (seq? form) (= 3 (count form))
             (= 'graphden.executor.runtime/resolve-arg (first form))
             (= '__args (second form)) (simple-keyword? (last form)))
    (last form)))


(defn- transparent-form?
  [head]
  ;; Ordinary calls evaluate their operands. Unknown macros and inliners can
  ;; reinterpret a map call as data, capture its callee, or introduce __args.
  (if (symbol? head)
    (let [v (resolve head)
          m (when (var? v) (meta v))]
      (and (or (not (special-symbol? head)) (contains? '#{if do let* fn* throw try catch finally} head))
           (or (not (:macro m)) (contains? #{#'clojure.core/let #'clojure.core/fn #'clojure.core/when} v))
           (or (not (:inline m)) (= 'clojure.core (some-> m :ns ns-name)))))
    true))


(defn literal-call-maps
  "Inspect defbase's resolver-expanded expressions. A callback argument must
   occur only as the callee of unary calls with literal keyword maps."
  [body]
  (let [calls (volatile! {}) escaped (volatile! #{}) valid? (volatile! true)]
    (letfn [(visit
              [form]
              (cond
                (not @valid?) nil
                (= '__args form) (vreset! valid? false)
                (resolved-argument form) (vswap! escaped conj (resolved-argument form))
                (seq? form)
                (let [[op & args] form
                      field (resolved-argument op)
                      arg (first args)]
                  (cond
                    (not (transparent-form? op)) (vreset! valid? false)
                    (and field (= 1 (count args)) (map? arg) (every? simple-keyword? (keys arg)))
                    (do (vswap! calls update field (fnil conj #{}) (set (keys arg))) (visit arg))
                    :else (run! visit form)))
                (coll? form) (run! visit form)))]
      (run! visit body)
      (when @valid? (not-empty (apply dissoc @calls @escaped))))))


(defn record-implementation!
  "Only the offline trusted-package loader binds the identity index. It
   lives for one load, including evaluation of every implementation module."
  [v calls]
  (IdentityHashMap/.put *implementation-calls* (var-get v) calls)
  v)


(defn annotate-signature
  [signature {:keys [impl args]}]
  (let [proven (into {}
                     (keep (fn [[field shapes]]
                             (let [arg (get args field)
                                   shape (if (map? arg) (:type arg) arg)]
                               (when (and (vector? shape) (= :fn (first shape)) (map? (second shape))
                                          (= #{(set (keys (second shape)))} shapes))
                                 [field shape]))))
                     (when *implementation-calls* (IdentityHashMap/.get *implementation-calls* impl)))]
    (cond-> signature (seq proven) (vary-meta assoc ::call-maps proven))))
