(ns graphden.input.offline-ui-operation-inputs
  "Keep one original JSON ingress value across the operation's fact readers."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.migration :as migration]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]
    [graphden.versioning.storage.input :as inputs]))


(def ^:private parser (ids/fn-id "web.crud" :parse-json-body))
(def ^:private jsonb (ids/primitive-fn-id :jsonb))


(def ^:private operation-inputs
  (into {}
        (map (fn [name]
               (let [id (ids/fn-id "app.ui-components" (keyword (str (clojure.core/name name) "-facts")))]
                 [(ids/slot-id id :input) [id (ids/fn-id "app.ui-components" name)]])))
        [:_editor-configuration-plan :_editor-server-call :_ui-components-create-preview :_ui-components-create-apply]))


(defn- exact-parser-writer?
  [{:keys [fns fields members]} {:keys [fn-id ref-fn-id slot-id org-id type-override-fn-id]}]
  (let [[fact owner] (operation-inputs slot-id)
        input (get-in fns [fact :input-type-fn-id])
        row (fns fn-id)]
    (and (= parser ref-fn-id) (nil? org-id) (nil? type-override-fn-id) (nil? (:org-id row))
         (= [owner] (:parent-ids row)) (= (:namespace-id row) (get-in fns [fact :namespace-id]))
         (= ["input" jsonb] ((juxt :name :type-fn-id) (fields slot-id)))
         (some #(= slot-id (:slot-id %)) (members input)))))


(defn- exact-fact-reads?
  [{:keys [by-id]} {:keys [slot-id]} {:keys [reads]}]
  (let [[fact] (operation-inputs slot-id)]
    (and (seq reads)
         (every? (fn [row]
                   (and (= [slot-id] (:target-path row))
                        (= fact (:ref-fn-id (by-id (peek (:scope-path row)))))))
                 reads))))


(defn replay
  "Restore the original parser writer and its complete checked native routes."
  [source plan history trusted]
  (let [writers (filterv #(operation-inputs (:slot-id %)) (:binding source))]
    (if (seq writers)
      (let [target (ordinary/index-target source plan)
            claims (when (every? (partial exact-parser-writer? target) writers)
                     (ordinary/inherited-value-claims source target history writers))]
        (if (and (seq claims) (every? true? (map (partial exact-fact-reads? target) writers claims)))
          (or (ordinary/install-group source plan claims (partial ordinary/verifies-inherited-values? target claims trusted)) plan)
          plan))
      plan)))


(def ^:private server-handler (ids/fn-id "app.ui-components" :_editor-server-call-handler))
(def ^:private server-facts (ids/fn-id "app.ui-components" :_editor-server-call-facts))
(def ^:private server-request (ids/slot-id server-facts :request))


(defn- server-request-reads
  [source plan emitted list-uses graph]
  (let [trace (routes/origin-cell-index graph server-handler {} {:mode :positional})
        parser-reader (:reader (scoped/parser-transport source graph emitted list-uses plan))
        observations (filterv #(= [:positional true server-handler :request]
                                  (mapv (:origin %) [:kind :entry? :fn-id :parameter])) (:reads trace))]
    (when (and (:complete? trace) parser-reader)
      (let [transport (fn [{:keys [fn-id slot-id uses callbacks item-id] :as reader}]
                        (if (= [server-facts server-request [] nil] [fn-id slot-id callbacks item-id])
                          (scoped/replay-address list-uses [uses [slot-id]])
                          (when-let [[scope path] (parser-reader reader)]
                            (scoped/replay-address list-uses [scope path]))))
            readers (mapv (comp transport :reader) observations)
            addresses (set readers)
            actual (into #{} (map second) addresses)
            expected #{[server-request] [(migration/derived-id :json-request-field parser)]}
            other-reads (remove (set observations) (:reads trace))]
        (when (and (seq readers) (every? some? readers) (= 2 (count addresses)) (= expected actual)
                   (every? (comp seq first) addresses)
                   (not-any? (comp addresses transport :reader) other-reads))
          {:physical (set (map :reader observations)) :addresses addresses})))))


(defn- checked-server-request?
  [reads trusted target]
  (try
    (let [storage (assoc target :bindings (:by-id target))
          {:keys [analysis]} (compile/analyze-stored (view/collect-frozen server-handler target) server-handler trusted)
          source [[server-handler []] [server-request]]
          public (:public-input analysis)]
      (and (= :checked (:status analysis))
           (= [:request] (mapv :name (get-in public [:root :fields])))
           (= [:input-field true source]
              ((juxt :kind :whole-bindable? :address) (get-in public [:routes [:request]])))
           (every? (fn [{:keys [id scope-path target-path] :as row}]
                     (inputs/validate-row! storage row)
                     (let [node (get-in analysis [:scopes scope-path :bindings [[server-handler scope-path] target-path]])]
                       (= [id source] [(:binding-id node) (get-in node [:reference :source])]))) reads)))
    (catch clojure.lang.ExceptionInfo error
      (if (contains? #{"input" "types" "compile"} (some-> error ex-data :type namespace))
        false
        (throw error)))))


(defn replay-server-request
  "Restore the one original positional Ring request used by the typed facts
   and by the parser, keeping both reader scopes and their declaration types."
  [source plan {:keys [graph cuts latest births]} trusted]
  (if-let [birth (get births server-handler)]
    (let [{:keys [fns fields members by-id]} (ordinary/index-target source plan)
          handler (fns server-handler)
          input (:input-type-fn-id handler)
          [stamp & newer] (filter #(= server-handler (:fn-id %)) (:fn-version source))]
      (if (and (uuid? input) (contains? trusted server-facts)
               (= [(ids/fn-id "web.errors" :json-envelope-response)] (:parent-ids handler))
               (nil? (:org-id handler)) (= ["request"] (:lambda-params handler) (:lambda-params stamp))
               stamp (empty? newer) (= birth (:change-revision stamp)) (nil? (:deleted-at stamp))
               (= ["request" (ids/fn-id "web.ring-adapter" :ring-request-shape)]
                  ((juxt :name :type-fn-id) (fields server-request)))
               (some #(= server-request (:slot-id %)) (members (get-in fns [server-facts :input-type-fn-id])))
               (not-any? #(= "request" (:name (fields (:slot-id %)))) (members input)))
        (let [root (get-in source [:branch 0 :id])
              lists (into #{} (keep #(when (:list-append %) (:id %))) (:binding source))
              list-uses (scoped/list-uses source by-id lists root)
              original (comp (partial server-request-reads source plan by-id list-uses) graph)
              stable (original latest)]
          (if (and stable (every? #(= stable (original %)) (subseq cuts >= birth < latest)))
            (let [paths (:addresses stable)
                  reads (mapv (fn [[scope path]]
                                {:id (migration/derived-id :archived-server-request server-handler scope path)
                                 :fn-id server-handler :scope-path scope :target-path path :expression-kind "projection"
                                 :projection-scope-path [] :projection-path [server-request] :value-present false}) (sort paths))
                  claim {:name "request" :stamp stamp :reads reads
                         :member {:id (ids/fn-slot-id input server-request) :fn-id input :slot-id server-request}
                         :position (inc (reduce max -1 (keep :position (members input))))}]
              (or (ordinary/install-group source plan [claim] (partial checked-server-request? reads trusted)) plan))
            plan))
        plan))
    plan))
