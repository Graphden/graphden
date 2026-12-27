(ns graphden.input.source-list-forms
  (:require
    [graphden.input.format :as format]
    [graphden.input.list-builder :refer [compiler-items parse-fragment]]
    [graphden.input.list-positions :as positions]
    [graphden.input.migration :as migration]
    [graphden.input.source-format :as original]
    [graphden.packages.records.ids :as ids]))


(defn- reject!
  [code]
  (throw (ex-info "Cannot lower list construction" {:type :input/list-builder :code code})))


(defn- source-item
  [name->id value]
  (cond
    (and (keyword? value) (contains? name->id value)) [:ref value]
    (not (map? value)) [:value value]
    (or (= #{:value} (set (keys value))) (original/legacy-literal-marker? value)) [:value (:value value)]
    (= #{:ref} (set (keys value))) [:ref (:ref value)]
    (and (= #{:ref :type} (set (keys value))) (format/list-reference-types (:type value)) (keyword? (:ref value)))
    [:ref (:ref value) {:type (:type value)}]
    (positions/marker? value) (positions/expression (:as value) value)
    (:as value) (reject! :positional-list-annotation-required)
    (or (:parent value) (:parents value)) (reject! :inline-list-item-origin-required)
    (some #(contains? value %) [:as :parent :parents :ref :value]) (reject! :unsupported-list-item-origin)
    :else [:value value]))


(defn- check-item!
  [actual expected raw]
  (when (and (not (:projection-slot-id expected)) (map? (:value actual)) (:as (:value actual)) (not (:literal actual)))
    (reject! :positional-list-input-required))
  (when-not (migration/same-edn? (if (:projection-slot-id expected) (assoc (dissoc expected :projection-slot-id :projection-owner-id) :value raw) expected) actual)
    (reject! :list-item-origin-mismatch)))


(defn source-form
  "Convert a legacy append's authored items to explicit expressions. The
   caller must establish that a bare vector was parsed as a list binding."
  [source name->id]
  (let [bare? (vector? source)
        items (if bare? source (:append source))]
    (when-not (and (vector? items)
                   (or bare? (and (map? source) (every? #{:append :closed} (keys source))
                                  (or (not (contains? source :closed)) (boolean? (:closed source))))))
      (reject! :unsupported-list-binding))
    [:list-builder {:items (mapv (partial source-item name->id) items)
                    :tail (if (:closed source) :closed :open)}]))


(defn source-fragment
  "Compare an original source append with its actual prepared binding and
   item rows. The caller resolves references in the definition's namespace.
   Bare vectors must have been classified as appends by the legacy parser."
  [{:keys [id fn-id slot-id list-append list-closed] :as binding} item-rows source name->id]
  (let [form (source-form source name->id)]
    (when-not (and (every? #{:kind :id :fn-id :slot-id :list-append :list-closed :value-present :value :ref-fn-id
                             :resolver-fn-id :type-override-fn-id :override-kind :required :terminal :description} (keys binding))
                   (= :binding (:kind binding)) (uuid? fn-id) (uuid? slot-id)
                   (= id (ids/binding-id fn-id slot-id)) (true? list-append)
                   (not-any? some? (map binding [:value :ref-fn-id :resolver-fn-id :type-override-fn-id
                                                 :override-kind :required :terminal :description]))
                   (false? (:value-present binding))
                   (= list-closed (when (map? source) (= :closed (get-in form [1 :tail])))))
      (reject! :unsupported-list-binding))
    (let [fragment (assoc (parse-fragment id form name->id fn-id) :owner-id fn-id :target-id slot-id)
          ordered (sort-by :position item-rows)]
      (when-not (= (count (:items fragment)) (count ordered)) (reject! :list-item-count-mismatch))
      (doseq [[actual expected raw] (map vector ordered (compiler-items fragment) (if (vector? source) source (:append source)))]
        (check-item! actual expected raw))
      fragment)))
