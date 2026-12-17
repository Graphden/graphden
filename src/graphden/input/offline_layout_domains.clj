(ns graphden.input.offline-layout-domains
  "Recover an inherited native list annotation whose primitive FK erased its element type."
  (:require
    [graphden.input.binding-domains :as domains]
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.records.parse :as parse]
    [graphden.types.core :as types]
    [graphden.types.field-receipt :as receipt]))


(defn- only-row
  [rows k id]
  (let [[row & more] (filter #(= id (k %)) rows)]
    (when (empty? more) row)))


(defn- declared-type
  [prepared signature writer component]
  (let [definition (get-in prepared [:defs-by-name component])
        annotation (get-in definition [:args :children])
        native (get-in prepared [:defs-by-name :hiccup :args :children :type])
        domain (get-in signature [:args :children])
        abi (get-in signature [:physical-abi :arguments :children])]
    (when (and (= :hiccup (:parent definition) (:name signature))
               (= "web.components" (:namespace definition))
               (= (:fn-id definition) (:fn-id writer) (ids/fn-id "web.components" component))
               (= :children (:as annotation)) (= native (:type annotation) [:list :hiccup-node])
               (= domain (types/resolve-alias native))
               (= (:slot-id writer) (:field-id abi) (ids/slot-id (:fn-id signature) :children))
               (= (:type-override-fn-id writer) (:type-id abi) (ids/primitive-fn-id :sequence)))
      (let [rows (parse/parse-prepared-module (assoc prepared :fn-defs [definition]))
            parsed (only-row rows :id (:id writer))]
        (when (= (dissoc parsed :kind) (dissoc writer :org-id :terminal)) domain)))))


(defn- component-inputs?
  [component domain fields]
  (let [expected (case component
                   :plain-div []
                   (:card :stack :row) [[:attrs {:attrs :any} false]]
                   [[:attrs [:union :null [:map [:union :keyword :text] :any]] false]])]
    (= (conj expected [:children domain false])
       (mapv (juxt :name :type :required-now?) fields))))


(defn replay-component
  "Keep the original annotation and attest only its matching erased domain."
  [source plan target index trusted prepared all-targets? component]
  (let [owner (ids/fn-id "web.components" component)
        parent (ids/fn-id "web.html" :hiccup)
        slot (ids/slot-id parent :children)
        id (ids/binding-id owner slot)
        input (migration/input-type-record {:id owner})
        record (:id input)
        writer (only-row (:binding source) :id id)
        signature (get-in trusted [parent :signature])
        row (get-in index [:by-id id])
        [branch & more] (:branch source)]
    (when (and branch (empty? more) (empty? (:branch-merge source)) (nil? (:base-branch-id branch))
               writer row (= parent (:fn-id signature)) (nil? (:org-id writer)) (nil? (:terminal writer))
               (= [parent] (:parent-ids (only-row (:fn source) :id owner)))
               (= input (get-in index [:fns record]))
               (= id (get-in plan [:mapping :binding-origins [[owner []] [slot]]]))
               (= [] (:scope-path row)) (nil? (:expression-kind row))
               (= (dissoc writer :list-append :list-closed) (migration/legacy-binding row)))
      (when-let [domain (declared-type prepared signature writer component)]
        (let [stamp (ordinary/archived-writer-stamp
                      {:branch (:id branch)
                       :writers {id (filter #(= id (:binding-id %)) (:binding-version source))}
                       :functions {owner (filter #(= owner (:fn-id %)) (:fn-version source))}} writer)
              event (only-row (:input-binding-version target) :input-binding-id id)
              version (only-row (:fn-version target) :fn-id record)
              birth (juxt :branch-id :change-id :change-revision)
              evidence (domains/authored owner [row] {id {:type domain :target-path [slot]
                                                          :type-override-fn-id (:type-override-fn-id writer)}} identity)
              constraint [receipt/binding-tag [] evidence]
              checked? (fn [t]
                         (when (and (= row (dissoc (get-in t [:by-id id]) :author-id :author-label))
                                    (= [parent] (get-in t [:fns owner :parent-ids]))
                                    (= record (get-in t [:fns owner :input-type-fn-id]))
                                    (nil? (get-in t [:fns record :constraint])))
                           (let [updated (assoc-in t [:fns record :constraint] constraint)
                                 ctx (view/collect-frozen owner updated)
                                 result (compile/compile-stored ctx owner trusted)]
                             (component-inputs? component domain (get-in result [:analysis :public-input :root :fields])))))
              attach (fn [key rows] (mapv #(cond-> % (= record (key %)) (assoc :constraint constraint)) rows))]
          (when (and stamp (nil? (:deleted-at version)) (nil? (:deleted-at event))
                     (= (:description writer) (:description stamp)) (= (:id stamp) (:id event))
                     (= (birth stamp) (birth event) (birth version)) (nil? (:constraint version))
                     (seq evidence) (checked? index) (all-targets? owner target index stamp checked?))
            (-> plan
                (update-in [:additions :fn] (partial attach :id))
                (update-in [:additions :fn-version] (partial attach :fn-id)))))))))


(defn replay
  "Restore independently verified children annotations on direct hiccup wrappers.
   Card and form are checked together with the contact page."
  [source plan target index trusted prepared all-targets?]
  (let [components (for [{component :name :keys [parent args] ns-label :namespace} (:fn-defs prepared)
                         :when (and (= "web.components" ns-label) (= :hiccup parent)
                                    (= :children (get-in args [:children :as]))
                                    (not (#{:card :form} component)))]
                     component)
        result (reduce (fn [current component]
                         (or (replay-component source current target index trusted prepared all-targets? component)
                             current))
                       plan (sort components))]
    (when-not (identical? plan result) result)))
