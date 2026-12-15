(ns graphden.input.offline-registry-import
  "Keep the imported owned-definition report in its archived request frame."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.list-read-domain :as domain]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-public-readers :as public-readers]
    [graphden.input.offline-revisions :as revisions]
    [graphden.input.read-view :as view]
    [graphden.packages.records.ids :as ids]))


(def ^:private registry (partial ids/fn-id "app.registry"))
(def ^:private report (registry :_imp-owned-names))
(def ^:private fork-report (registry :_fork-owned-names))
(def ^:private definitions (registry :_imp-defs))
(def ^:private route (registry :api-import-graph))
(def ^:private owned-names (ids/fn-id "core.system" :platform-owned-def-names))
(def ^:private lookup (ids/fn-id "core.collections" :get))
(def ^:private default-path [(ids/slot-id lookup :default)])


(defn- only
  [[value & others]]
  (when (empty? others) value))


(defn- archived-writer
  [graph]
  (let [readers (public-readers/ownership graph report)
        reader (first (get readers :fn-defs))
        [writer-id] (:uses reader)
        writer (only (filter #(= writer-id (:id %)) (vals (:binding-by-fn-slot graph))))]
    (when (and (= [owned-names] (get-in graph [:fn-map report :parent-ids])
                  (get-in graph [:fn-map fork-report :parent-ids]))
               (= #{:fn-defs} (set (keys readers))) (= 1 (count (get readers :fn-defs)))
               (= [definitions (ids/slot-id definitions :fn-defs) []]
                  ((juxt :fn-id :slot-id :callbacks) reader))
               (= 1 (count (:uses reader))) (= [report definitions] ((juxt :fn-id :ref-fn-id) writer)))
      writer)))


(defn- restore-reader
  [source plan index writer stamp]
  (let [field (:slot-id writer)
        input (get-in index [:fns report :input-type-fn-id])
        members (get-in index [:members input])
        stored (get-in index [:by-id (:id writer)])
        donor (only (filter (fn [row]
                              (= [[field] "projection" [] [field] false]
                                 ((juxt :target-path :expression-kind :projection-scope-path :projection-path :value-present) row)))
                            (get-in index [:bindings fork-report])))]
    (when (and (uuid? input) (seq (:scope-path donor))
               (= [report [] [field] "ref" definitions false]
                  ((juxt :fn-id :scope-path :target-path :expression-kind :ref-fn-id :value-present) stored))
               (= "fn-defs" (get-in index [:fields field :name]))
               (not-any? #(= "fn-defs" (get-in index [:fields (:slot-id %) :name])) members))
      (let [member {:id (ids/fn-slot-id input field) :fn-id input :slot-id field}
            row (assoc donor :fn-id report :id (migration/derived-id :archived-import-owned-reader (:id writer)))]
        (ordinary/install-group source plan [{:owner report :stamp stamp :member member
                                              :position (inc (reduce max -1 (keep :position members)))
                                              :reads [row]}] some?)))))


(defn- restore-default
  [plan index original stamp trusted]
  (let [{:keys [analysis]} (compile/analyze-stored (view/collect-frozen report index) report trusted)
        capture (only (mapcat :external-captures (vals (:closures analysis))))
        [[root scope] path :as address] (:target capture)
        node (get-in analysis [:scopes scope])
        getter (:fn-id node)
        key-path (ids/slot-id lookup :key)
        source (:signature-source node)
        reference (get-in original [:binding-by-fn-slot [getter key-path]])]
    (when (and (= :checked (:status analysis)) (= root report) (= path default-path)
               (= :get (get-in source [:root-entry :name]))
               (domain/native-source? source lookup '{:coll [:union :null [:list :any] [:map a :any] [:set :any]]
                                                      :key :any :default :any} :any #{})
               (= [lookup] (get-in original [:fn-map getter :parent-ids]))
               (= [true :name] ((juxt :value-present :value) reference))
               (nil? (get-in original [:binding-by-fn-slot [getter (first default-path)]]))
               (not (contains? (:bindings node) address)))
      (let [row {:id (migration/derived-id :archived-import-native-nil report scope path)
                 :fn-id report :scope-path scope :target-path path
                 :expression-kind "value" :value-present true :value nil}
            candidate (ordinary/append-archived-projection plan index stamp row)]
        (when-not (identical? plan candidate) candidate)))))


(defn- closed?
  [index owner names trusted]
  (let [{:keys [analysis]} (compile/compile-stored (view/collect-frozen owner index) owner trusted)]
    (and (= :checked (:status analysis))
         (= names (mapv :name (get-in analysis [:public-input :root :fields])))
         (not-any? (comp seq :external-captures val) (:closures analysis)))))


(defn replay
  "Restore the skipped-owner report with the unchanged native lookup default."
  [source plan {:keys [graph latest cuts births]} with-original trusted]
  (or (when (and graph (= (births report) (births fork-report)) (pos-int? (births report)))
        (try
          (let [original (graph latest)
                writer (with-original #(archived-writer original))
                stamp (ordinary/archived-writer-stamp
                        {:branch (get-in source [:branch 0 :id])
                         :functions (group-by :fn-id (:fn-version source))
                         :writers (group-by :binding-id (:binding-version source))} writer)
                index (ordinary/index-target source plan)
                active (subseq cuts >= (births report))]
            (when (and stamp (= (births report) (:change-revision stamp))
                       (with-original #(every? (fn [cut] (= writer (archived-writer (graph cut)))) active)))
              (when-let [reader (restore-reader source plan index writer stamp)]
                (let [intermediate (ordinary/index-target ((revisions/structured-target-at source reader) latest) {})]
                  (when-let [candidate (restore-default reader intermediate original stamp trusted)]
                    (let [at (revisions/structured-target-at source candidate)]
                      (when (every? (fn [cut]
                                      (let [index (ordinary/index-target (at cut) {})]
                                        (and (closed? index report [:fn-defs] trusted)
                                             (closed? index route [] trusted)))) active)
                        candidate)))))))
          (catch clojure.lang.ExceptionInfo error
            (when-not (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
              (throw error)))))
      plan))
