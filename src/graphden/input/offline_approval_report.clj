(ns graphden.input.offline-approval-report
  "Share the approval display inputs between direct reports and both status views."
  (:require
    [graphden.input.callback-map :as callback]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.packages.records.ids :as ids]))


(def ^:private report (ids/fn-id "app.branches" :approvals-report))
(def ^:private status (ids/fn-id "app.branches" :_approval-status-approvers))
(def ^:private handler (ids/fn-id "app.branches" :list-approvals-handler))
(def ^:private arguments [:stamp :target-branch-id :approver-ids :approvals :author-id :allow-self?])


(defn- replacement
  [idx graph uses original k]
  (let [field (paths/slot idx report (name k))
        writer (paths/local-row idx status field)
        readers (original #(paths/original-reads graph writer))]
    (prove! (and (= "ref" (:expression-kind writer)) (= (if (= k :approvals) 1 3) (count readers))))
    (mapv (fn [{:keys [slot-id] :as reader}]
            (paths/project report field (scoped/replay-address uses [(:uses reader) [slot-id]])))
          readers)))


(defn- duplicated
  [bindings prefix {:keys [scope-path target-path projection-path]}]
  (let [via (into prefix scope-path)
        row (one (filter #(and (= via (:scope-path %)) (= target-path (:target-path %))) bindings))]
    (prove! (callback/exact-projection-fallback? prefix projection-path row))
    (dissoc row :author-id :author-label)))


(defn- proposal
  [idx graph uses original _]
  (let [rows (sort-by :id (mapcat #(replacement idx graph uses original %) arguments))
        bindings (get-in idx [:bindings handler])
        prefixes (into (sorted-set)
                       (for [{:keys [scope-path]} bindings
                             [n edge] (map-indexed vector scope-path)
                             :when (= status (get-in idx [:by-id edge :ref-fn-id]))]
                         (subvec scope-path 0 (inc n))))]
    (prove! (and (= [report] (get-in idx [:fns status :parent-ids])) (= 2 (count prefixes))))
    [{:changes [{:rows (vec rows)}]
      :drop (vec (for [prefix prefixes row rows] (duplicated bindings prefix row)))
      :callers [handler]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {report true status true} :observe-at proposal
                   :labels {report [:approvals :stamp :target-branch-id :approver-ids :author-id :allow-self?]
                            status arguments}
                   :version-kind :approval-report-input}))
