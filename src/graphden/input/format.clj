(ns graphden.input.format
  "Version boundary shared by the offline reader and the legacy loader."
  (:require
    [graphden.input.public-cell-form :as cell-form]
    [graphden.types.core.shapes :as shapes]))


(defn local-projection?
  [form]
  (and (vector? form) (= 2 (count form)) (= :project (first form))
       (vector? (second form)) (= 1 (count (second form))) (simple-keyword? (first (second form)))))


(def ^:private inline-metadata
  #{:description :return-type :return-type-wide? :lambda-params :expects-effects
    :effects :branch-local? :tags})


(defn- inline-shape?
  [body body-keys]
  (and (map? body)
       (or (and (keyword? (:parent body)) (not (contains? body :parents)))
           (and (not (contains? body :parent)) (vector? (:parents body))
                (seq (:parents body)) (every? keyword? (:parents body))))
       (every? (into inline-metadata body-keys) (keys body))))


(defn- fields?
  [fields]
  (and (map? fields) (every? simple-keyword? (keys fields))))


(defn legacy-inline?
  "Direct inline forms. The legacy parser decides the meaning of each arg."
  [body]
  (and (inline-shape? body #{:parent :parents :args})
       (or (not (contains? body :args)) (fields? (:args body)))))


(defn- replace-inline-fields
  "Update a field map without moving its key. A nested inline's legacy ID
   includes the printed contents and ordering of the enclosing argument map."
  [body from to fields]
  (into (empty body)
        (keep (fn [[k v]]
                (cond
                  (= from k) [to fields]
                  (#{:legacy-forms :legacy-order :legacy-args-order :legacy-scope-names :legacy-scope-copies :input :configure} k) nil
                  :else [k v])))
        body))


(declare inline-origin configuration-type?)


(defn inline-binding-body
  "Extract a supported legacy direct declaration. The enclosing field's type
   pin belongs to the binding and was excluded from the legacy child hash."
  [form]
  (when (and (map? form) (or (contains? form :parent) (contains? form :parents)))
    (let [body (dissoc form :type)]
      (when (and (legacy-inline? body)
                 (or (not (contains? form :type)) (configuration-type? (:type form))))
        body))))


(defn- inline-type-position?
  [spelling]
  (and (vector? spelling) (= 2 (count spelling)) (= :inline-type (first spelling))
       (nat-int? (second spelling))))


(defn- add-inline-type
  [form spelling type]
  (when (inline-type-position? spelling)
    (when-let [body (inline-origin form)]
      (let [entries (vec body)
            index (second spelling)]
        (when (<= index (count entries))
          (apply array-map (mapcat identity (into (conj (subvec entries 0 index) [:type type])
                                                  (subvec entries index)))))))))


(defn- typed-origin
  [form spelling type]
  (when (and (vector? form) (= 2 (count form)))
    (let [[op value] form]
      (if (and (= :ref op) (map? value))
        (when-let [original (add-inline-type value spelling type)] [original])
        (when (contains? #{nil :type-first} spelling)
          (let [key (case op
                      :value :value
                      :ref (when (keyword? value) :ref)
                      :project (when (local-projection? form) :as)
                      nil)
                value (if (= key :as) (first value) value)]
            (when key
              [(if (= :type-first spelling)
                 (array-map :type type key value)
                 (array-map key value :type type))])))))))


(defn- positional-spelling?
  [spelling]
  (and (vector? spelling) (= 2 (count spelling)) (= :position (first spelling))
       (let [fields (second spelling)]
         (and (vector? fields) (= (count fields) (count (set fields)))
              (some #{:as} fields)
              (every? #{:as :type :description :required} fields)))))


(defn- list-projection-name
  [form]
  (when (and (vector? form) (<= 2 (count form) 3) (local-projection? (subvec form 0 2)))
    (first (second form))))


(defn- original-position
  [form spelling input]
  (when-let [field (list-projection-name form)]
    (let [fields (second spelling)
          spec (get input field)
          policy (get form 2 {})]
      (when (and (positional-spelling? spelling) (map? policy)
                 (= (set (keys policy)) (disj (set fields) :as :type))
                 (map? spec) (contains? spec :type))
        (let [raw (assoc policy :as field :type (:type spec))]
          [(apply array-map (mapcat (juxt identity raw) fields))])))))


(defn legacy-literal-marker?
  "An explicit legacy value with its redundant literal marker."
  [form]
  (and (map? form) (= #{:value :literal?} (set (keys form))) (true? (:literal? form))))


(defn- marked-literal-spelling
  [form]
  (if (= :literal? (ffirst form)) :literal-marker-first :literal-marker-last))


(defn- original-marked-literal
  [spelling value]
  (case spelling
    :literal-marker-first [(array-map :literal? true :value value)]
    :literal-marker-last [(array-map :value value :literal? true)]
    nil))


(def list-reference-types #{:int :text :bool :keyword :numeric :uuid :jsonb})


(defn typed-list-reference?
  [form]
  (and (vector? form) (= 3 (count form)) (= :ref (first form)) (keyword? (second form))
       (map? (peek form)) (= #{:type} (set (keys (peek form)))) (or (list-reference-types (:type (peek form))) (qualified-keyword? (:type (peek form))))))


(defn- list-origin?
  [spelling]
  (and (vector? spelling) (contains? #{3 4} (count spelling)) (= :list-origin (first spelling))
       (or (= 3 (count spelling)) (= :open (nth spelling 3)))
       (contains? #{:vector [:append] [:append :closed] [:closed :append]} (second spelling))
       (map? (nth spelling 2))
       (every? nat-int? (keys (nth spelling 2)))
       (every? #(or (#{:value-wrapper :ref-wrapper :literal-marker-first :literal-marker-last :type-first} %)
                    (positional-spelling? %))
               (vals (nth spelling 2)))))


(defn- original-list-item
  [item spelling input]
  (when (vector? item)
    (let [[op value] item]
      (cond
        (= :project op) (original-position item spelling input)
        (typed-list-reference? item) (typed-origin [:ref value] spelling (:type (peek item)))
        (= 2 (count item))
        (case op
          :value (case spelling
                   nil [value]
                   :value-wrapper [{:value value}]
                   (original-marked-literal spelling value))
          :ref (case spelling
                 nil (cond (keyword? value) [value]
                           (map? value) (when-let [origin (inline-origin value)] [origin]))
                 :ref-wrapper (when (keyword? value) [{:ref value}])
                 nil)
          nil)))))


(defn- original-list
  [{:keys [items tail] :as spec} spelling input]
  (when (and (list-origin? spelling) (map? spec) (= #{:items :tail} (set (keys spec)))
             (vector? items) (#{:open :append-only :closed} tail))
    (let [[_ wrapper overrides authored-tail] spelling
          originals (mapv #(original-list-item %2 (get overrides %1) input) (range) items)
          closed? (= :closed (or authored-tail tail))]
      (when (and (every? #(< % (count items)) (keys overrides))
                 (every? some? originals)
                 (or (nil? authored-tail) (= :closed tail))
                 (or (not closed?) (and (vector? wrapper) (some #{:closed} wrapper))))
        (let [items (mapv first originals)]
          [(if (= :vector wrapper)
             items
             (apply array-map (mapcat #(vector % (if (= % :append) items closed?)) wrapper)))])))))


(defn- described-rename?
  [spelling]
  (and (vector? spelling) (= 2 (count spelling)) (= :rename (first spelling))
       (let [order (second spelling)]
         (and (vector? order) (= (count order) (count (set order)))
              (contains? #{#{:as :description} #{:as :type :description}} (set order))))))


(defn- original-leaf
  [form spelling assertion input scoped?]
  (cond
    (described-rename? spelling)
    (when (local-projection? form)
      (let [order (second spelling)
            fields (assoc assertion :as (first (second form)))]
        (when (= (set order) (set (keys fields)))
          [(apply array-map (mapcat (juxt identity fields) order))])))
    (:type assertion) (typed-origin form spelling (:type assertion))
    (and (nil? spelling) (not (coll? form))) [form]
    (and (vector? form) (= 2 (count form)))
    (let [[op value] form]
      (case op
        :list-builder (original-list value spelling input)
        :value (case spelling
                 nil [{:value value}]
                 :bare-value (when (or scoped? (coll? value)) [value])
                 (original-marked-literal spelling value))
        :ref (case spelling
               nil (cond
                     (keyword? value) [value]
                     (map? value) (when-let [origin (inline-origin value)] [origin]))
               :ref-wrapper (when (keyword? value) [{:ref value}])
               nil)
        :project (when (and (nil? spelling) (local-projection? form)) [{:as (first value)}])
        nil))))


(defn- callable-input-type?
  [value-type? type]
  (and (vector? type) (= 3 (count type)) (= :fn (first type))
       (fields? (second type)) (every? value-type? (vals (second type)))
       (value-type? (nth type 2))))


(defn- projected-callable-type?
  [form input type]
  (and (local-projection? form) (callable-input-type? configuration-type? type)
       (= type (get-in input [(first (second form)) :type]))))


(defn- scoped-reference-type?
  [form assertion]
  (and (vector? form) (= 2 (count form)) (= :ref (first form))
       (keyword? (second form)) (map? assertion) (= #{:type} (set (keys assertion)))
       (configuration-type? (:type assertion))))


(defn- inline-default-copy?
  [bind path origin spec]
  (let [producer (get bind (if (= 1 (count origin)) (first origin) origin))]
    (and (vector? path) (vector? origin) (< 1 (count path)) (seq origin)
         (not= path origin) (= (peek path) (peek origin))
         (not (contains? bind path))
         (vector? producer) (= 2 (count producer)) (= :ref (first producer))
         (= {:default [:project origin]} spec))))


(defn- valid-inline-configuration?
  [{:keys [bind configure input legacy-forms legacy-scope-names legacy-scope-copies] :as body}]
  (or (not (contains? body :configure))
      (and (map? configure)
           (every? (fn [[path spec]]
                     (let [local? (and (vector? path) (= 1 (count path)))
                           field (if local? (first path) (get legacy-scope-names path))
                           spelling (get legacy-forms field)
                           annotation? (and (vector? spelling) (= :annotation (first spelling)))]
                       (or (inline-default-copy? bind path (get legacy-scope-copies path) spec)
                           (and (simple-keyword? field)
                                (or annotation? (and local? (contains? bind field))
                                    (and (not local?) (scoped-reference-type? (get bind path) spec)))
                                (map? spec) (every? #{:type :description} (keys spec))
                                (or (contains? spec :type) annotation? (described-rename? spelling))
                                (or (not (contains? spec :description)) (string? (:description spec)))
                                (or (not (contains? spec :type))
                                    (and (configuration-type? (:type spec))
                                         (not (callable-input-type? configuration-type? (:type spec))))
                                    (and (= :ref (first (get bind path (get bind field)))) (configuration-type? (:type spec)))
                                    (and local? (projected-callable-type? (get bind field) input (:type spec))))))))
                   configure))))


(defn- projection-fields
  [form]
  (cond
    (local-projection? form) [(first (second form))]
    (and (vector? form) (= :list-builder (first form)) (vector? (get-in form [1 :items])))
    (keep list-projection-name (get-in form [1 :items]))))


(defn- valid-inline-input?
  [{:keys [bind input] :as body}]
  (let [aliases (into #{} (mapcat projection-fields) (vals bind))]
    (if (contains? body :input)
      (and (seq aliases) (map? input) (= aliases (set (keys input))))
      (empty? aliases))))


(defn- restore-inline-order
  [{:keys [legacy-order] :as body} original]
  (if (contains? body :legacy-order)
    (when (and (vector? legacy-order)
               (= (count original) (count legacy-order))
               (= (set (keys original)) (set legacy-order)))
      (apply array-map (mapcat (juxt identity original) legacy-order)))
    original))


(defn- annotation-spelling?
  [spelling]
  (and (vector? spelling) (= 2 (count spelling)) (= :annotation (first spelling))
       (vector? (second spelling)) (= (count (second spelling)) (count (set (second spelling))))
       (contains? #{#{:as} #{:as :description} #{:as :type} #{:as :type :description}} (set (second spelling)))))


(defn- original-annotation
  [field spelling spec]
  (let [spelling-keys (second spelling)]
    (when (and (annotation-spelling? spelling) (= (disj (set spelling-keys) :as) (set (keys spec))))
      (let [raw (assoc spec :as field)]
        [field (apply array-map (mapcat (juxt identity raw) spelling-keys))]))))


(defn- restore-argument-order
  [body arguments]
  (if (contains? body :legacy-args-order)
    (let [order (:legacy-args-order body)]
      (when (and (vector? order) (= (count arguments) (count order))
                 (= (set (keys arguments)) (set order)))
        (apply array-map (mapcat (juxt identity arguments) order))))
    arguments))


(defn inline-public-cells
  "Identify generated bindings only when the helper, its raw projection and
   an actual copied reader all describe the same public field."
  [{:keys [bind input legacy-scope-copies]}]
  (into {}
        (keep (fn [[path origin]]
                (let [field (when (vector? origin) (first origin))
                      target (get bind path)
                      helper (when (local-projection? target) (first (second target)))]
                  (when (and (vector? path) (vector? origin) (= [field] origin) (simple-keyword? field)
                             (= field (peek path)) (local-projection? target)
                             (not= field helper)
                             (= cell-form/expression (get bind helper))
                             (= {:type :any :required true} (get input helper))
                             (= [:project origin] (get bind [helper :raw]))
                             (false? (:required (get input field))))
                    [helper field])))) legacy-scope-copies))


(defn inline-generated-keys
  [body]
  (mapcat #(vector % [% :raw]) (keys (inline-public-cells body))))


(defn inline-source-fields
  "Map each inline binding and scoped annotation to its original name. Scoped keys
   need an explicit spelling. Extra reads must point to the original binding."
  [{:keys [bind configure legacy-scope-names legacy-scope-copies] :as body}]
  (when (and (map? bind) (or (nil? configure) (map? configure)))
    (let [cells (inline-public-cells body)
          bind (apply dissoc bind (inline-generated-keys body))
          local (filter simple-keyword? (keys bind))
          scoped-binds (remove simple-keyword? (keys bind))
          scoped-configs (filter #(and (vector? %) (< 1 (count %))) (keys configure))
          both (filter #(contains? bind %) scoped-configs)
          scoped (set (concat scoped-binds scoped-configs))
          copies (or legacy-scope-copies {})
          names (or legacy-scope-names {})]
      (when (and (map? names) (map? copies)
                 (= scoped (into (set (keys names)) (keys copies)))
                 (= (count scoped) (+ (count names) (count copies)))
                 (every? #(scoped-reference-type? (get bind %) (get configure %)) both)
                 (or (seq scoped) (not (contains? body :legacy-scope-names)))
                 (or (seq copies) (not (contains? body :legacy-scope-copies)))
                 (every? (fn [[copy origin]]
                           (let [local? (and (vector? origin) (= 1 (count origin)) (contains? (:input body) (first origin)))
                                 form (get bind (if local? (first origin) origin))]
                             (or (and local? (nil? form) (= (peek copy) (first origin))
                                      (false? (get-in body [:input (first origin) :required]))
                                      (not (contains? configure copy))
                                      (let [reader (get bind copy)]
                                        (and (local-projection? reader)
                                             (or (= origin (second reader))
                                                 (= (first origin) (cells (first (second reader))))))))
                                 (and (or (contains? names origin) (and local? (= (peek copy) (first origin)) (= :ref (first form))))
                                      (if (contains? configure copy)
                                        (inline-default-copy? bind copy origin (get configure copy))
                                        (and (vector? form) (= 2 (count form))
                                             (case (first form)
                                               :value (= form (get bind copy))
                                               :ref (= [:project origin] (get bind copy))
                                               false))))))) copies)
                 (every? #(and (vector? %) (> (count %) 1) (every? simple-keyword? %)) scoped)
                 (every? (fn [path]
                           (let [form (get bind path)]
                             (and (vector? form) (= 2 (count form)) (#{:value :ref :project} (first form)))))
                         scoped-binds)
                 (every? simple-keyword? (vals names))
                 (= (+ (count local) (count names)) (count (set (into (vec local) (vals names)))))
                 (not-any? #(contains? configure [%]) (map names scoped-configs)))
        (into names (map (juxt identity identity)) local)))))


(defn- direct-inline-input?
  [input]
  (and (fields? input) (seq input)
       (every? (fn [spec]
                 (and (map? spec) (= #{:type :required} (set (keys spec)))
                      (true? (:required spec)) (configuration-type? (:type spec))))
               (vals input))))


(defn inline-origin
  "Recover the legacy body from direct v2 binds. :legacy-forms records
   spellings that explicit expressions or configuration would erase.
   The prefix and position of an inline use are supplied by its parent."
  [body]
  (when (inline-shape? body #{:parent :parents :bind :legacy-forms :legacy-order :legacy-args-order :legacy-scope-names
                              :legacy-scope-copies :input :configure})
    (if-not (contains? body :bind)
      (when-not (some #(contains? body %) [:legacy-forms :legacy-order :legacy-args-order :legacy-scope-names
                                           :legacy-scope-copies :configure])
        (if (contains? body :input)
          (when (direct-inline-input? (:input body))
            (replace-inline-fields body :input :args (:input body)))
          body))
      (let [{:keys [bind input legacy-forms configure legacy-scope-copies]} body
            source-fields (inline-source-fields body)
            bind (apply dissoc bind (concat (keys legacy-scope-copies) (inline-generated-keys body)))
            source-names (into #{} (map #(get source-fields %)) (keys (when source-fields bind)))]
        (when (and source-fields (valid-inline-configuration? body) (valid-inline-input? body)
                   (or (not (contains? body :legacy-forms))
                       (and (map? legacy-forms)
                            (every? #(or (contains? source-names %) (annotation-spelling? (get legacy-forms %))) (keys legacy-forms))
                            (every? #(or (#{:bare-value :ref-wrapper :type-first :literal-marker-first :literal-marker-last} %)
                                         (inline-type-position? %) (list-origin? %) (annotation-spelling? %) (described-rename? %))
                                    (vals legacy-forms)))))
          (let [annotation-paths (into {} (map (fn [[path field]] [field path])) (:legacy-scope-names body))
                originals (mapv (fn [[key-path form]]
                                  (let [field (get source-fields key-path)]
                                    (when-let [[original] (original-leaf form (get legacy-forms field)
                                                                         (get configure (if (vector? key-path) key-path [field])) input
                                                                         (vector? key-path))]
                                      [field original])))
                                bind)
                annotations (mapv (fn [[field spelling]]
                                    (when-not (contains? source-names field)
                                      (original-annotation field spelling (get configure (get annotation-paths field [field])))))
                                  (filter (comp annotation-spelling? val) legacy-forms))
                originals (into originals annotations)]
            (when (every? some? originals)
              (when-let [arguments (restore-argument-order body (into (empty bind) originals))]
                (restore-inline-order body (replace-inline-fields body :bind :args arguments))))))))))


(defn- migrated-asserted-leaf
  [raw [op _ :as expression] assertion]
  (cond
    (and (= :ref op) (inline-binding-body raw))
    [expression [:inline-type (count (take-while #(not= :type %) (keys raw)))]]

    (and (local-projection? expression) (contains? assertion :description)
         (= (assoc assertion :as (first (second expression))) raw))
    [expression [:rename (vec (keys raw))]]

    :else
    (when-let [key (case op :value :value :ref :ref :project :as nil)]
      (when (and (map? raw) (= #{:type key} (set (keys raw))))
        [(if (= op :ref) [:ref (:ref raw)] expression)
         (when (= :type (ffirst raw)) :type-first)]))))


(defn- list-spelling
  [raw tail]
  (let [bare? (vector? raw)
        tail (if (= :append-only tail) :open tail)
        items (if bare? raw (:append raw))
        authored-tail (if (and (not bare?) (true? (:closed raw))) :closed :open)]
    (when (or (= authored-tail tail) (and (= :open authored-tail) (= :closed tail)))
      (cond-> [:list-origin (if bare? :vector (vec (keys raw)))
               (into (sorted-map)
                     (keep-indexed (fn [position item]
                                     (when (map? item)
                                       (case (set (keys item))
                                         #{:value} [position :value-wrapper]
                                         #{:ref} [position :ref-wrapper]
                                         #{:ref :type} (when (= :type (ffirst item)) [position :type-first])
                                         #{:value :literal?} (when (legacy-literal-marker? item)
                                                               [position (marked-literal-spelling item)])
                                         (when (contains? item :as)
                                           [position [:position (vec (keys item))]])))))
                     items)]
        ;; Source spelling is evidence only. The caller independently proves
        ;; that this native continuation can be closed before emitting it.
        (not= authored-tail tail) (conj authored-tail)))))


(defn- migrated-leaf
  [raw [op _ :as expression] assertion]
  (if assertion
    (migrated-asserted-leaf raw expression assertion)
    (case op
      :list-builder (when-let [spelling (list-spelling raw (:tail (second expression)))]
                      [expression spelling])
      :value (cond
               (and (map? raw) (= #{:value} (set (keys raw)))) [expression nil]
               (legacy-literal-marker? raw) [expression (marked-literal-spelling raw)]
               (coll? raw) [expression :bare-value]
               :else [raw nil])
      :ref (cond
             (legacy-inline? raw) [expression nil]
             (keyword? raw) [[:ref raw] nil]
             (and (map? raw) (= #{:ref} (set (keys raw))) (keyword? (:ref raw)))
             [[:ref (:ref raw)] :ref-wrapper])
      :project (when (local-projection? expression) [expression nil])
      nil)))


(defn migrate-inline
  "Form a v2 body with the source argument order and spelling. The
   caller must compare the reconstructed body and independently check its UUID."
  [body {:keys [bind configure legacy-scope-names legacy-scope-copies] :as proposed}]
  (cond
    (not (contains? body :args)) body
    (and (empty? bind) (empty? configure) (direct-inline-input? (:input proposed))
         (= (:args body) (:input proposed)))
    (replace-inline-fields body :args :input (:args body))
    :else
    (let [source-fields (inline-source-fields (assoc proposed :bind (get proposed :bind {})))
          destination (into {} (map (fn [[path field]] [field path])) source-fields)
          leaves (mapv (fn [[k raw]]
                         (let [target (get destination k k)
                               expression (get bind target)
                               config-path (if (vector? target) target [k])]
                           (if (and (not (contains? bind target)) (map? raw) (= k (:as raw))
                                    (= (select-keys raw [:type :description]) (get configure config-path))
                                    (contains? #{#{:as} #{:as :description} #{:as :type} #{:as :type :description}} (set (keys raw))))
                             [k target ::annotation [:annotation (vec (keys raw))]]
                             (when-let [[form spelling] (migrated-leaf raw expression (get configure config-path))]
                               (if (and (vector? target) (= :value (first expression)) (= raw form) (nil? spelling))
                                 [k target expression :bare-value]
                                 [k target form spelling])))))
                       (:args body))]
      (when (and source-fields (every? some? leaves))
        (let [fields (into (empty (:args body)) (keep (fn [[_ target form _]] (when (not= ::annotation form) [target form]))) leaves)
              fields (into fields (select-keys bind (concat (keys legacy-scope-copies) (inline-generated-keys proposed))))
              spellings (into (array-map) (keep (fn [[k _ _ spelling]] (when spelling [k spelling]))) leaves)
              migrated (cond-> (into (replace-inline-fields body :args :bind fields)
                                     (select-keys proposed [:input :configure]))
                         (seq spellings) (assoc :legacy-forms spellings)
                         (seq legacy-scope-names) (assoc :legacy-scope-names legacy-scope-names)
                         (seq legacy-scope-copies) (assoc :legacy-scope-copies legacy-scope-copies)
                         (some #(= ::annotation (nth % 2)) leaves) (assoc :legacy-args-order (vec (keys (:args body)))))
              restored (inline-origin migrated)]
          (cond-> migrated
            (and restored (not= (keys (:args body)) (keys (:args restored))))
            (assoc :legacy-args-order (vec (keys (:args body))))

            (and restored (not= (seq (keys body)) (seq (keys restored))))
            (assoc :legacy-order (vec (keys body)))))))))


(defn collection-type?
  "A source leaf or a collection of supported arity with accepted leaf forms."
  [leaf? type]
  (or (leaf? type)
      (and (shapes/text-enum-constraint type) (leaf? :text))
      (and (vector? type) (= 3 (count type)) (= [:refine :int] (subvec type 0 2))
           (let [constraint (nth type 2)]
             (and (vector? constraint) (= 2 (count constraint))
                  (#{:= :> :>= :< :<=} (first constraint)) (integer? (second constraint)))))
      (and (vector? type)
           (case (first type)
             (:list :set) (= 2 (count type))
             :map (= 3 (count type))
             (:tuple :union) (< 1 (count type))
             false)
           (every? (partial collection-type? leaf?) (rest type)))))


(defn collection-with-record-leaves?
  "Check collection operands that may themselves carry inline records.
   A record at the root requires its own field identities and rows."
  [leaf? type]
  (letfn [(leaf-or-record?
            [value]
            (or (leaf? value)
                (and (map? value) (seq value) (every? simple-keyword? (keys value))
                     (every? (partial collection-type? leaf-or-record?) (vals value)))))]
    (and (not (map? type)) (collection-type? leaf-or-record? type))))


(defn configuration-type?
  "Type assertions retain collection/record schemas and explicit callable
   contracts. Declaration replay independently checks their stored type rows."
  [type]
  (or (collection-with-record-leaves? keyword? type)
      (callable-input-type? (partial collection-with-record-leaves? keyword?) type)
      (and (map? type) (seq type) (every? simple-keyword? (keys type))
           (every? (partial collection-with-record-leaves? keyword?) (vals type)))))


(defn projection-input-type?
  "A source-derived field may retain collection or callable type variables
   from its parent declaration. Callable effects and execution constraints
   require a separate source witness."
  [type]
  (let [value-type? (partial collection-with-record-leaves? #(or (keyword? %) (simple-symbol? %)))]
    (or (value-type? type) (configuration-type? type) (callable-input-type? value-type? type))))


(defn require-v2!
  [module]
  (when-not (and (map? module) (= 2 (:input-format module)))
    (throw (ex-info "Structured source requires input format 2"
                    {:type :input/invalid-module :code :input-format-2-required}))))


(defn require-legacy!
  "Reject unsupported headers before the legacy loader validates or executes
   anything in the module. An absent header and explicit version 1 are v1."
  [module path]
  (when (and (map? module) (contains? module :input-format)
             (not= 1 (:input-format module)))
    (throw (ex-info "Module input format is not supported by the production loader"
                    {:type :package-error/input-format :code :unsupported-input-format
                     :path path})))
  (when (some (fn [definition]
                (and (map? definition)
                     (some #(contains? definition %) [:input :bind :configure])))
              (:fns module))
    (throw (ex-info "Structured input declarations require the offline version 2 reader"
                    {:type :package-error/input-format :code :mixed-input-format
                     :path path}))))
