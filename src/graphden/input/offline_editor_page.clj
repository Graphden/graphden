(ns graphden.input.offline-editor-page
  "Share the page's optional lookup fallback across rewritten asset lists."
  (:require
    [graphden.input.compile :as compile]
    [graphden.input.offline-mounted-inputs :as mounted]
    [graphden.input.offline-reader-paths :as paths :refer [one prove!]]
    [graphden.input.offline-scoped :as scoped]
    [graphden.input.read-view :as view]
    [graphden.input.source-env-routes :as routes]
    [graphden.packages.records.ids :as ids]))


(def ^:private page (ids/fn-id "app.editor" :page))
(def ^:private fallback (ids/slot-id (ids/fn-id "core.collections" :get) :default))


(defn- asset-site
  "CSS list expansion coalesces two aliases. HTMX now routes through
   the tag and attribute references before reaching the same URL."
  [sites [via target :as address]]
  (if (sites address)
    address
    (one (for [[path slot :as site] sites
               :when (and (= target slot) (= (take 2 via) (take 2 path))
                          (or (and (= (count path) (count via)) (= (drop 3 via) (drop 3 path)))
                              (and (= (count path) (+ 2 (count via))) (= (drop 2 via) (drop 4 path)))))]
           site))))


(defn- proposal
  [idx graph uses original trusted]
  (let [input (get-in idx [:fns page :input-type-fn-id])
        readers (original #(:readers (routes/supplied-reader-ownership graph page :default)))
        archived (set (map #(paths/alias-source idx (scoped/replay-address uses [(:uses %) [(:slot-id %)]])) readers))
        result (compile/compile-stored (view/collect-frozen page idx) page trusted)
        fields (filter #(= :input-field (:kind %)) (vals (get-in result [:analysis :public-input :routes])))
        sites (set (for [{[[id via] target] :address :as field} fields]
                     (do (prove! (= [page [fallback] :default :any false] [id target (:name field) (:type field) (:required field)]))
                         [via target])))]
    (prove! (and (= 14 (count archived)) (= 12 (count fields) (count sites))
                 (= 10 (count (filter sites archived)))
                 (= sites (set (map (partial asset-site sites) archived)))))
    [{:changes [{:member {:id (ids/fn-slot-id input fallback) :fn-id input :slot-id fallback
                          :position (inc (apply max (map :position (get-in idx [:members input]))))}
                 :rows (mapv #(paths/project page fallback %) (sort sites))}]}]))


(defn replay
  [source plan history original trusted]
  (mounted/replay source plan history original trusted
                  {:operations {page true} :observe-at proposal :labels [:default] :version-kind :editor-page}))
