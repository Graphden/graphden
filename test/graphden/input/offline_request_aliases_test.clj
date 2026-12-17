(ns graphden.input.offline-request-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback]
    [graphden.input.migration :as migration]
    [graphden.input.offline-request-aliases :as aliases]
    [graphden.input.stored-request-program :as program]
    [graphden.packages.records.ids :as ids]))


(deftest shared-extractor-needs-every-relative-projection
  (let [parent (ids/fn-id "web.crud" :extract-entity-params)
        request (ids/slot-id parent :request)
        target (random-uuid)
        prefixes [[(random-uuid)] [(random-uuid)]]
        paths (repeatedly 12 #(vector (random-uuid)))
        projections (mapv (fn [path]
                            {:id (migration/derived-id :forwarded-field parent path target)
                             :fn-id parent :scope-path path :target-path [target] :value-present false
                             :expression-kind "projection" :projection-path [request] :projection-scope-path []}) paths)
        bindings (into {} (map (juxt :id identity)) projections)
        profiles (into {} (for [prefix prefixes]
                            [prefix {:rows (mapv (fn [path]
                                                   {:id (random-uuid) :ref-fn-id callback/selector-id
                                                    :scope-path (into prefix path) :target-path [target]}) paths)}]))
        forwarded (into {} (for [{:keys [rows]} (vals profiles) [row projection] (map vector rows projections)]
                             [(:id row) (:id projection)]))
        check #(#'program/covered-projections %1 profiles %2 (set (keys forwarded)))
        first-id (first (keys forwarded))]
    (is (= (set (keys bindings)) (check bindings forwarded)))
    (is (= #{} (check bindings {})))
    (is (nil? (check bindings (dissoc forwarded first-id))))
    (is (nil? (check bindings (assoc forwarded first-id (random-uuid)))))
    (is (nil? (check (assoc-in bindings [(forwarded first-id) :required] true) forwarded)))
    (is (nil? (check (assoc-in bindings [(forwarded first-id) :projection-path] [(random-uuid)]) forwarded)))))


(deftest request-lookup-keeps-the-archived-key-order
  (let [[parent edge callee owner via target projection] (repeatedly 7 random-uuid)
        id (migration/derived-id :callback-envelope-lookup owner [edge via] [target])
        selection {:fn-id owner :id id :ref-fn-id callback/selector-id :scope-path [edge via] :target-path [target]}
        row {:id projection :scope-path [via] :target-path [target]}
        declaration {:id owner :constraint (callback/declaration (random-uuid) parent (random-uuid) #{id} {})}
        preferred ["keyword" "request"]
        secondary ["uuid" (str target)]
        packed #(callback/pack declaration [[(str id) %1 %2 nil]])
        proof #(#'aliases/replacements {:fns {owner %} :by-id {edge {:id edge :ref-fn-id callee} id selection}}
                                       #{callee} [row])]
    (is (= {owner {id projection}} (proof (packed preferred secondary))))
    (is (thrown? clojure.lang.ExceptionInfo (proof (packed secondary preferred))))))
