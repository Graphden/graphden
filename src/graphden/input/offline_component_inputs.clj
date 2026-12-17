(ns graphden.input.offline-component-inputs
  "Recover the input record shared by the getters in stock component views."
  (:require
    [graphden.input.list-builder :as lists]
    [graphden.input.list-constructor-receipt :as receipt]
    [graphden.input.offline-forwarded-inputs :as forwarded]
    [graphden.input.offline-input-changes :as changes]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private account (partial ids/fn-id "app.ui-account-menu"))
(def ^:private catalog (partial ids/fn-id "app.ui-tutorial-catalog"))


(def ^:private views
  {(ids/fn-id "app.ui-recents" :root-view) #{"state" "inputs"}
   (catalog :root-view) #{"inputs"}
   (account :_root-base-view) #{"state" "theme"}})


(defn- catalog-run
  "Each chapter receives one run from partition-by. The inner map must
   consume that run instead of the collection of all runs."
  [plan graph]
  (let [owner (catalog :_section-rows)
        slot (ids/slot-id owner :run)
        coll (ids/slot-id (ids/fn-id "core.hof" :map) :coll)
        id (ids/binding-id owner coll)
        field (get-in graph [:slot-map slot])
        reader (one (:readers (routes/supplied-reader-ownership graph owner :run)))
        edit (fn [row]
               (prove! (= [owner [] [coll] nil false (:type-fn-id field)]
                          (mapv row [:fn-id :scope-path :target-path :expression-kind :value-present :type-override-fn-id])))
               (assoc row :expression-kind "projection" :projection-scope-path [] :projection-path [slot]))]
    (prove! (and (= coll (:source-slot-id field)) (= (catalog :_catalog-lessons) (:type-fn-id field))
                 (= [owner slot [] []] (mapv reader [:fn-id :slot-id :uses :callbacks]))))
    (-> plan
        (update-in [:additions :input-binding] changes/revise :id id edit)
        (update-in [:additions :input-binding-version] changes/revise :input-binding-id id edit))))


(defn- common-rows
  "Keep the inferred element type of both menu buttons through the generated list."
  [plan index]
  (let [owner (account :_account-menu-common-rows)
        field (ids/slot-id (ids/fn-id "core.collections" :list) :items)
        row (one (get-in index [:bindings owner]))
        origin (lists/origin owner field (:id row))
        builder (:builder-id origin)
        items (get-in index [:bindings builder])
        fragment (assoc origin :tail :append-only :resolved-identity? true :items items)
        signature #(receipt/receipt fragment (ids/primitive-fn-id :any) (ids/primitive-fn-id :sequence) %)
        refine (fn [f]
                 (prove! (= (signature [:list :any]) (:constraint f)))
                 (assoc f :constraint (signature '[:list a])))]
    (prove! (and (= [owner [] [field] "ref" builder] (mapv row [:fn-id :scope-path :target-path :expression-kind :ref-fn-id]))
                 (= 2 (count items))
                 (= (set (map account [:settings-row :organization-row])) (set (map :ref-fn-id items)))))
    (-> plan
        (update-in [:additions :fn] changes/revise :id builder refine)
        (update-in [:additions :fn-version] changes/revise :fn-id builder refine))))


(defn- getter-fields
  [index owner writers]
  (let [input (get-in index [:fns owner :input-type-fn-id])
        start (inc (reduce max -1 (map :position (get-in index [:members input]))))]
    (mapv (fn [label position]
            (let [slots (mapv #(paths/slot index (:ref-fn-id %) label) writers)
                  field (first (sort slots))
                  shape #(select-keys (get-in index [:fields %]) [:type-fn-id :required :org-id :name])]
              (prove! (and (uuid? field) (apply = (map shape slots))))
              {:member {:fn-id input :slot-id field :id (ids/fn-slot-id input field) :position position}
               :rows (mapv (fn [writer slot] (paths/project owner field [[(:id writer)] [slot]])) writers slots)}))
          ["input" "default"] [start (inc start)])))


(defn- projected-reads
  [idx owner slot]
  (filter #(and (= [slot] (:projection-path %)) (seq (:scope-path %)))
          (get-in idx [:bindings owner])))


(defn- without-captures
  "Reconstruct the original proof even if an earlier stage already installed
   a subset. Remove only its memberships and scoped reads from the proof index."
  [index writers]
  (reduce (fn [idx {:keys [fn-id slot-id]}]
            (let [input (get-in idx [:fns fn-id :input-type-fn-id])
                  reads (projected-reads idx fn-id slot-id)]
              (-> idx
                  (update-in [:members input] #(filterv (fn [m] (not= slot-id (:slot-id m))) %))
                  (update :by-id #(apply dissoc % (map :id reads))))))
          index writers))


(defn- restore
  [source plan {:keys [births latest graph cuts] :as history} original trusted writers pending]
  (let [index (ordinary/index-target source plan)
        grouped (group-by :fn-id writers)
        birth (one (set (map births (keys views))))
        before (graph latest)
        trace (partial ordinary/stable-value-readers (fn [_ reader] (seq (:uses reader))))
        prior (remove (comp pending :id) writers)
        proof-index (without-captures index prior)
        claims (original #(ordinary/inherited-capture-claims source proof-index history trace writers))]
    (prove! (and (contains? cuts birth) (= (set (keys views)) (set (keys grouped)))
                 (every? #(and (= #{:input :default} (:inputs %)) (empty? (:heirs %))) claims)
                 (= views (update-vals (group-by :owner claims) #(set (map :name %))))))
    (let [captured (ordinary/install-group source plan (filterv (comp pending :writer) claims) (constantly true))
          _ (prove! captured)
          captured-index (ordinary/index-target source captured)
          edits (vec (mapcat #(getter-fields captured-index % (grouped %)) (sort (keys grouped))))
          prepared (-> (original #(catalog-run captured before)) (common-rows index))
          candidate (changes/install source prepared index edits (keys views) :component-member-version)
          at (revisions/structured-target-at source candidate)]
      (doseq [cut (subseq cuts >= birth)]
        (let [current (ordinary/index-target (at cut) {})
              storage (assoc current :bindings (:by-id current))
              g (graph cut)]
          (prove! (= (get-in before [:slot-map (ids/slot-id (catalog :_section-rows) :run)])
                     (get-in g [:slot-map (ids/slot-id (catalog :_section-rows) :run)])))
          (doseq [{:keys [owner member reads]} claims]
            (prove! (= (:slot-id member) (paths/slot current owner (get-in current [:fields (:slot-id member) :name]))))
            (prove! (= (set (map :id reads)) (set (map :id (projected-reads current owner (:slot-id member))))))
            (doseq [r reads]
              (prove! (= r (select-keys (get-in current [:by-id (:id r)]) (keys r))))))
          (doseq [id (concat (map :writer claims) (map :id (mapcat :reads claims)) (map :id (mapcat :rows edits)))]
            (inputs/validate-row! storage (get-in current [:by-id id])))
          (doseq [owner (keys views)]
            (prove! (forwarded/checked? g current owner :public {} original trusted)))))
      candidate)))


(defn replay
  "Validate all three component view interfaces at every shipped revision."
  [source plan history original trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))
        writers (filterv #(views (:fn-id %)) (:binding source))]
    (if (and (:graph history) (= 5 (count writers)) (some (comp pending :id) writers) (= 1 (count (:branch source))))
      (try
        (restore source plan history original trusted writers pending)
        (catch clojure.lang.ExceptionInfo error
          (let [type (:type (ex-data error))]
            (if (or (= ::paths/unsupported type)
                    (contains? #{"input" "types" "compile" "graphden.input.source-env-routes"} (some-> type namespace)))
              plan
              (throw error)))))
      plan)))
