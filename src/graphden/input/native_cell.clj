(ns graphden.input.native-cell
  "Compile a closed native cell once per declaration and compiled JVM plan."
  (:require
    [graphden.executor.runtime :as runtime]
    [graphden.input.list-read-domain :as domain]
    [graphden.packages.records.ids :as ids]))


(def ^:private cell (ids/fn-id "core.concurrency" :cell))
(def ^:private initial (ids/slot-id cell :initial-value))


(defn required?
  "A missing compile-time marker on the native cell must not change its lifetime."
  [{:keys [base-fn-id root-entry]}]
  (or (= cell base-fn-id) (:compile-time-value? root-entry)))


(defn- literal?
  [v]
  (or (nil? v) (boolean? v) (keyword? v) (string? v) (uuid? v)
      (integer? v) (float? v) (decimal? v) (ratio? v)
      (and (map? v) (not (record? v)) (every? literal? (keys v)) (every? literal? (vals v)))
      (and (or (vector? v) (set? v)) (every? literal? v))))


(defn- direct-initializer
  "Use the frozen row itself as the identity of this version. A caller's
   override, a reference or a resolver cannot establish a persistent cell."
  [analysis declarations bindings scope implementation]
  (let [node (get-in analysis [:scopes (second scope)])
        target (:fn-id node)
        address [scope [initial]]
        bound (get-in node [:bindings address])
        row (get bindings (:binding-id bound))
        root (:root-entry implementation)]
    (when (and (domain/native? analysis {scope implementation} scope cell {:initial-value :any} :any #{})
               (not-any? implementation [:record-constructor? :generated-list :compile-delayed-list])
               (true? (:compile-time-value? root)) (= #{:jvm-server} (:execution root))
               (= cell (get-in declarations [cell :id]))
               (= [cell] (get-in declarations [target :parent-ids]))
               (= target (get-in declarations [target :id]) (:origin-fn-id bound) (:fn-id row))
               (= (ids/binding-id target initial) (:binding-id bound) (:id row))
               (= #{address} (set (keys (:bindings node))))
               (= [[] [initial] nil] ((juxt :scope-path :target-path :resolver-fn-id) row)))
      row)))


(defn declaration
  "Bake only literal initializers. A checked value reference runs through the
   normal frame so each top-level invocation gets a fresh cell."
  [analysis declarations bindings expressions scope implementation]
  (when-let [row (direct-initializer analysis declarations bindings scope implementation)]
    (let [address [scope [initial]]
          bound (get-in analysis [:scopes (second scope) :bindings address])
          expression (get expressions address)
          value (:value row)
          target (:ref-fn-id row)]
      (cond
        (and (= "value" (:expression-kind row)) (:value-present row)
             (literal? value)
             (= :literal (get-in bound [:reference :mode]))
             (= {:kind :value :value value} (:expression bound))
             (= {:op :literal :value value :type :any} expression))
        row

        (and (= "ref" (:expression-kind row)) (false? (:value-present row))
             (uuid? target) (= :value (get-in bound [:reference :mode]))
             (= {:kind :ref :fn-id target} (:expression bound))
             (= :invoke (:op expression)) (= (:id row) (:binding-id expression))
             (= target (:target-id expression)))
        ::per-call))))


(defn bake
  "All use sites must name the same frozen row and native implementation.
   Check the complete set before executing any initializer."
  [plan]
  (let [cells (filter (comp ::declaration val) (:scopes plan))
        groups (vals (group-by (comp :target-id val) cells))]
    (doseq [[[_ first-use] & others] groups
            [scope usage] others]
      (when-not (and (identical? (::declaration first-use) (::declaration usage))
                     (identical? (:impl first-use) (:impl usage)))
        (throw (ex-info "Inconsistent native cell declaration"
                        {:type :input/compile-rejected :code :conflicting-cell-declaration :scope scope}))))
    (reduce (fn [out uses]
              (let [{:keys [impl] row ::declaration} (val (first uses))
                    value (impl {:initial-value (runtime/thunk (constantly (:value row)))} {})
                    baked (constantly value)]
                (reduce (fn [p [scope _]] (assoc-in p [:scopes scope :impl] baked)) out uses)))
            plan groups)))
