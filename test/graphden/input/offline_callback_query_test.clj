(ns graphden.input.offline-callback-query-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback-map]
    [graphden.input.migration :as migration]
    [graphden.input.offline-callback-maps :as maps]
    [graphden.input.offline-query-key :as query-key]
    [graphden.packages.records.ids :as ids]))


(deftest preserve-the-order-of-authenticated-query-keys
  (doseq [named? [false true]]
    (let [[parent edge callback nested use carrier field] (repeatedly 7 random-uuid)
          query (ids/fn-id "web.crud" :query-param)
          port (ids/slot-id query :param-name)
          previous-id (migration/derived-id :query-projection query [use] [field])
          previous {:id previous-id :fn-id query :scope-path [use] :target-path [field]
                    :expression-kind "projection" :value-present false
                    :projection-scope-path [] :projection-path [port]}
          address [[nested use] [field]]
          ordered (cond-> [field] named? (conj :param-name))
          claim {:physical address :keys ordered :steps [[address previous-id]]
                 :fallback {:expression-kind "value" :value-present true :value nil}}
          fields {field {:id field :name "param-name"}}
          split (fn [original selected]
                  (#'maps/split-forwarded-selection {:rows {previous-id original} :stored-fields fields :query-label field}
                                                   callback carrier #{} [selected]))
          {:keys [rows forwarded]} (split previous claim)
          [selector _ preferred secondary] rows
          handler {:id edge :fn-id parent :scope-path [] :ref-fn-id callback :expression-kind "ref"
                   :target-path [(ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler)]}
          constraint (callback-map/declaration edge parent carrier #{(:id selector)} forwarded)
          ctx {:bindings {edge handler previous-id previous (:id selector) selector}
               :fields fields :fns {callback {:constraint constraint}}}
          overlay (fn [row prefix]
                    (assoc row :scope-path [] :origin-fn-id (:fn-id row) :origin-use-path prefix))
          replacement (overlay selector [edge])
          both [(overlay previous [edge nested]) replacement]
          select-input #(callback-map/with-forwarding % [parent [edge nested use]] both)]
      (is (= ordered (into [] (keep :value) [preferred secondary])))
      (is (= {(:id selector) previous-id} forwarded))
      (is (nil? (split (assoc previous :id (random-uuid)) claim)))
      (is (nil? (split (assoc previous :required true) claim)))
      (is (nil? (split previous (assoc claim :keys [(random-uuid) :param-name]))))
      (is (= [replacement] (select-input ctx)))
      (is (= both (select-input (update-in ctx [:fns callback] dissoc :constraint))))
      (is (= both (select-input (assoc-in ctx [:fields field :name] "other")))))))


(deftest close-only-the-unused-nil-request-after-all-three-selectors
  (let [query (ids/fn-id "web.crud" :query-param)
        request (ids/slot-id query :request)
        record (random-uuid) owner (random-uuid) carrier (random-uuid)
        parent (random-uuid) edge (random-uuid) source [[edge] [request]]
        projections (mapv (fn [_]
                            (let [scope [(random-uuid)] target [(random-uuid)]]
                              {:id (migration/derived-id :query-projection query scope target)
                               :fn-id query :scope-path scope :target-path target :expression-kind "projection"
                               :projection-scope-path [] :projection-path [request] :value-present false}))
                          (range 3))
        claims (mapv (fn [{:keys [id scope-path target-path]}]
                       (let [physical [(into [edge] scope-path) target-path]]
                         {:address source :physical physical :steps [[physical id]] :keys [:request (first target-path)]
                          :fallback {:expression-kind "value" :value-present true :value nil}})) projections)
        context {:graph {:fn-map {parent {:id parent} owner {:id owner :parent-ids [query]} query {:id query}}}
                 :functions {owner {:input-type-fn-id record}}
                 :stored-fields (into {request {:name "request" :type-fn-id (ids/fn-id "web.ring-adapter" :ring-request-shape)}}
                                      (map #(vector (first (:target-path %)) {:name "request"})) projections)
                 :members {record [{:slot-id request :input-default {:value nil}}]}
                 :rows (into {edge {:ref-fn-id owner}} (map (juxt :id identity)) projections)
                 :query-label (random-uuid)
                 :query-users {[query [] request] projections}}
        split #(#'maps/split-forwarded-selection %1 parent carrier %2 %3)
        result (split context #{} claims)
        extra (assoc (first projections) :id (random-uuid))]
    (is (= 3 (count (:forwarded result))))
    (is (= {:fn-id parent :scope-path [edge] :target-path [request] :expression-kind "value"
            :value-present true :value nil}
           (dissoc (last (:rows result)) :id)))
    (is (nil? (split context #{source} claims)))
    (is (nil? (split context #{} (pop claims))))
    (is (nil? (split context #{} (assoc-in claims [0 :fallback :value] false))))
    (is (nil? (split (assoc-in context [:members record 0 :input-default] {:value false}) #{} claims)))
    (is (nil? (split (assoc-in context [:query-users [owner [] request]] [extra]) #{} claims)))
    (is (nil? (split (assoc-in context [:query-users [parent [edge] request]] [extra]) #{} claims)))
    (is (nil? (split (update-in context [:query-users [query [] request]] conj extra) #{} claims)))))


(deftest nullable-native-string-keeps-the-archived-key-order
  (let [slot (ids/slot-id (ids/fn-id "core.strings" :str-to-keyword) :string)
        alias (random-uuid)]
    (is (query-key/ordered-label? alias [slot] [alias]))
    (is (query-key/ordered-label? alias [slot] [alias :param-name]))
    (is (not (query-key/ordered-label? alias [slot] [:param-name alias])))
    (is (not (query-key/ordered-label? alias [slot] [(random-uuid)])))))


(deftest nullable-query-substitution-is-local-to-the-certified-callback
  (let [[parent edge owner caller via-owner alias] (repeatedly 6 random-uuid)
        choice (ids/fn-id "core.logic" :coalesce)
        query (ids/fn-id "web.crud" :query-param)
        original (ids/fn-id "web.crud" :_query-param-keyword-key)
        nullable (ids/fn-id "web.crud" :_query-param-nullable-key)
        getter (ids/fn-id "core.collections" :get)
        via (ids/binding-id query (ids/slot-id choice :default))
        old (ids/binding-id via-owner (ids/slot-id choice :value))
        list-id (ids/binding-id original (ids/slot-id (ids/fn-id "core.collections" :get-in) :path))
        request (ids/slot-id original :request)
        label (ids/slot-id alias :param-name)
        string (ids/slot-id (ids/fn-id "core.strings" :str-to-keyword) :string)
        projection (fn [scope target source] (#'query-key/projection scope target (ids/slot-id query source)))
        req (projection [via old] request :request)
        key (projection [via old list-id (ids/binding-list-item-id list-id 1)] label :param-name)
        ref (fn [fn-id id scope slot target]
              {:id id :fn-id fn-id :scope-path scope :target-path [slot]
               :expression-kind "ref" :ref-fn-id target :value-present false})
        original-ref (ref via-owner old [] (ids/slot-id choice :value) original)
        prefix [caller via]
        replacement (migration/derived-id :callback-query-key owner prefix)
        redirect (ref owner replacement prefix (ids/slot-id choice :value) nullable)
        selector (fn [arg field]
                   (let [scope (conj prefix replacement (ids/binding-id nullable (ids/slot-id getter arg)))]
                     (ref owner (migration/derived-id :callback-envelope-lookup owner scope [field])
                          scope field callback-map/selector-id)))
        coll (selector :coll request)
        kw (selector :key string)
        claims {replacement old (:id coll) (:id req) (:id kw) (:id key)}
        handler (ref parent edge [] (ids/slot-id (ids/fn-id "app.common" :assoc-handler) :handler) owner)
        ctx {:bindings (into {} (map (juxt :id identity))
                             [handler original-ref req key redirect coll kw (ref query via [] (ids/slot-id choice :default) via-owner)])
             :fields {request {:name "request"} label {:name "param-name"}}
             :fns {owner {:constraint (callback-map/declaration edge parent (random-uuid) (keys claims) claims)}}}
        at (fn [row path] (assoc row :origin-fn-id (:fn-id row) :origin-use-path path))
        stage (fn [ctx path originals suffix]
                (let [overlay (at (assoc redirect :scope-path suffix) [edge])
                      rows (conj (mapv #(at % path) originals) overlay)]
                  (callback-map/with-query-readers ctx [parent path] rows)))
        read-counts #(vector (count (stage % [edge caller] [req key] [via]))
                             (count (stage % [edge caller via] [original-ref] [])))]
    (is (= [1 1] (read-counts ctx)))
    (is (callback-map/local-query-reader? ctx [parent [edge caller via]] (at (assoc redirect :scope-path []) [edge])))
    (doseq [changed [(dissoc ctx :fns) (update ctx :bindings dissoc (:id kw))
                     (assoc-in ctx [:bindings (:id coll) :required] true)
                     (assoc-in ctx [:bindings old :type-override-fn-id] (random-uuid))
                     (assoc-in ctx [:bindings replacement :scope-path] [via])]]
      (is (not (callback-map/local-query-reader? changed [parent [edge caller via]] (at (assoc redirect :scope-path []) [edge]))))
      (is (= [3 2] (read-counts changed))))))
