(ns graphden.input.offline-registry-publish
  "Keep the archived Registry publication inputs in their original frames."
  (:require
    [graphden.executor.compile.surface :as surface]
    [graphden.input.offline-ordinary-captures :as ordinary]
    [graphden.input.source-env-routes :as routes]))


(def ^:private archived-writers
  #{#uuid "65d9e284-fc13-50b7-872b-a71e12d71978"
    #uuid "8a6ce9f4-0346-50e7-85cd-67e8d8d8f662"
    #uuid "bce41268-b446-5f92-b13a-44d1a9681529"
    #uuid "bd85ec10-5904-5bfe-99a1-abc3c5e24c0d"
    #uuid "f0f491a8-973a-5999-9757-9c9968049358"})


(defn- list-readers
  [index graph owner writer]
  (let [literal? (true? (:value-present writer))
        observe (if literal? routes/literal-reader-index routes/reference-reader-index)
        owns-writer? #(= (:id writer) (:binding-id (key %)))
        capture (fn [arguments]
                  (let [{:keys [complete? readers-by-origin initializers]} (observe graph owner writer arguments)
                        readers (into #{} (comp (filter owns-writer?) (mapcat val)) readers-by-origin)
                        modes (into #{} (comp (filter owns-writer?) (mapcat val) (map :mode)) initializers)]
                    (when (and complete? (seq readers) (or literal? (= #{:value} modes))
                               (every? #(and (or (seq (:uses %)) (:item-id %))
                                             (ordinary/exact-list-reader? index graph %)) readers))
                      readers)))
        accepted (:accepted (surface/surface-names owner graph))
        supplied (surface/translate-arguments (surface/surface-entries owner graph)
                                              (zipmap (sort accepted) (repeatedly #(Object.))))
        readers (capture {})]
    (when (and (some (comp seq :uses) readers)
               (or (empty? supplied) (= readers (capture supplied)))
               (or (empty? supplied) (not-any? (comp seq :callbacks) readers)
                   (= readers (capture (update-vals supplied (constantly nil))))))
      (ordinary/relay-readers index graph (into #{} (filter (comp seq :uses)) readers)))))


(defn replay-inputs
  "Recover the named publish values whose original uses include ordered list items."
  [source plan history with-schema trusted]
  (let [pending (into #{} (keep #(when (= :cross-reference-input (:code %)) (:id %))) (:exceptions plan))]
    (if (every? pending archived-writers)
      (let [index (ordinary/index-target source plan)
            writers (filterv (comp archived-writers :id) (:binding source))
            claims (ordinary/inherited-capture-claims source index history (memoize (partial list-readers index)) writers)]
        (or (when (= archived-writers (into #{} (map :writer) claims))
              (ordinary/install-group source plan claims
                                      #(with-schema (fn [] (ordinary/verifies-inherited-values? index claims trusted %)))))
            plan))
      plan)))
