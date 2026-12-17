(ns graphden.input.offline-catalog-rows
  "Carry the lesson label through the section mapper. Direct calls with
   only a run use the four catalog lookups' original fallback values."
  (:require
    [graphden.input.migration :as migration]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-public-aliases :as public]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.packages.records.ids :as ids]
    [graphden.ui.migration-targets :as targets]))


(def ^:private section (targets/catalog :_section-rows))
(def ^:private root (targets/catalog :root-view))
(def ^:private label (targets/catalog :_catalog-text-only-copy))
(def ^:private inputs (targets/catalog :_catalog-inputs))


(def ^:private readers
  {:query (targets/catalog :_catalog-query-input) :resume (targets/catalog :_catalog-resume-input)
   :lessons (targets/catalog :_catalog-lessons-input) :text-only-copy label})


(defn- member
  [input slot position]
  {:id (ids/fn-slot-id input slot) :fn-id input :slot-id slot :position position})


(defn- fallback
  [idx input field position child]
  (let [slot (get-in idx [:fields child])
        k (keyword (:name slot))
        reader (readers k)
        literal (fn [key]
                  (let [row (paths/local-row idx reader (ids/slot-id (ids/fn-id "core.collections" :get) key))]
                    (prove! (= ["value" true] ((juxt :expression-kind :value-present) row)))
                    (:value row)))
        name (str "fallback-" (:name slot))
        id (ids/slot-id section (keyword name))]
    (prove! (and reader (= k (literal :key))))
    {:slot (assoc slot :id id :name name)
     :member (member input id position)
     :rows [{:id (ids/binding-id section id) :fn-id section :scope-path [] :target-path [id]
             :expression-kind "value" :value-present true :value (literal :default)}
            {:id (migration/derived-id :catalog-fallback section child) :fn-id section :scope-path []
             :target-path [field child] :value-present false :projection-path [id] :projection-scope-path []}]}))


(defn- proposal
  [idx _ _ _ _]
  (let [[row n] (one (get (public/callers idx #{section}) section))
        prior (dissoc row :author-id :author-label)
        field (paths/slot idx label "inputs")
        input (get-in idx [:fns section :input-type-fn-id])
        children (sort (map :slot-id (get-in idx [:members inputs])))
        via (:scope-path row)]
    (prove! (and (= inputs (get-in idx [:fields field :type-fn-id]))
                 (= 4 (count children))
                 (= label (get-in idx [:by-id (peek via) :ref-fn-id]))
                 (= [root "projection" [] [(paths/slot idx root "inputs")] [field]]
                    ((juxt :fn-id :expression-kind :projection-scope-path :projection-path :target-path) row))))
    [{:callers [root (targets/catalog :catalog-component)]
      :changes (conj (mapv (partial fallback idx input field) (range 3 7) children)
                     {:member (member input field 2)
                      :rows [(paths/project section field [(subvec via n) [field]])]})
      :moves [{:move [prior (assoc prior :scope-path (subvec via 0 n))]}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {section true} :observe-at proposal :labels [:run :inputs]
                   :version-kind :catalog-section}))
