(ns graphden.input.offline-ui-operation-inputs
  "Keep one original JSON ingress value across the operation's fact readers."
  (:require
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.packages.records.ids :as ids]))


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
