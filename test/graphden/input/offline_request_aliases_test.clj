(ns graphden.input.offline-request-aliases-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.input.callback-map :as callback]
    [graphden.input.migration :as migration]
    [graphden.input.offline-request-aliases :as aliases]
    [graphden.input.projections :as projections]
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


(deftest prepared-extractor-only-retires-its-generated-request-relay
  (let [[owner edge other] (repeatedly 3 random-uuid)
        request (ids/slot-id (ids/fn-id "web.crud" :extract-entity-params) :request)
        id (migration/derived-id :installed-request-reader owner [edge] request)
        row {:id id :fn-id owner :scope-path [edge] :target-path [request] :value-present false
             :expression-kind "projection" :projection-scope-path [] :projection-path [request]}
        bindings {edge {:id edge :fn-id owner :ref-fn-id (ids/fn-id "web.crud" :_create-extracted)} id row}
        profiles {[other edge] {}}
        removed #(#'program/extracted-request-relays % profiles)]
    (is (= #{id} (removed bindings)))
    (is (= #{} (#'program/extracted-request-relays bindings {[other] {}})))
    (doseq [changed [(assoc-in bindings [id :public-root] true)
                     (assoc-in bindings [id :projection-path] [other])
                     (assoc-in bindings [id :scope-path] [other edge])
                     (assoc-in bindings [edge :ref-fn-id] other)
                     (assoc-in bindings [edge :fn-id] other)]]
      (is (empty? (removed changed))))))


(deftest optional-form-end-is-limited-to-the-original-selector-fallback
  (let [handler (ids/fn-id "web.crud" :create-entity-handler)
        end (ids/slot-id (ids/fn-id "core.strings" :subs) :end)
        via [(random-uuid)]
        root (random-uuid)
        prefix [(random-uuid)]
        id (migration/derived-id :callback-envelope-lookup handler via [end])
        op #(migration/derived-id :callback-envelope-operand id %)
        path #(vector (ids/slot-id callback/selector-id %))
        literal (fn [key value]
                  {:fn-id handler :scope-path (conj via id) :target-path (path key)
                   :expression-kind "value" :value-present true :value value})
        bindings {id {:fn-id handler :ref-fn-id callback/selector-id :scope-path via :target-path [end]}
                  (op :preferred) (literal :preferred end)
                  (op :secondary) (literal :secondary :end)}
        node {:fn-id callback/selector-id
              :signature-source {:base-fn-id callback/selector-id :root-entry {:fn-id callback/selector-id}
                                 :argument-paths {:fallback (path :fallback)}}}
        entry {:origin-fn-id handler :binding-id (op :fallback)
               :address [[root (conj (into prefix via) id)] (path :fallback)]}
        optional? (fn [rows child field]
                    (#'projections/optional-form-end? {:bindings rows} node child [[root prefix] [end]]
                                                      field {:name :fallback :type :any}))
        field {:name :end :type :int :required false}]
    (is (optional? bindings entry field))
    (is (not (optional? bindings entry (assoc field :required true))))
    (is (not (optional? bindings entry (assoc field :default 1))))
    (is (not (optional? bindings (assoc entry :origin-fn-id (random-uuid)) field)))
    (is (not (optional? (assoc-in bindings [(op :secondary) :value] :start) entry field)))
    (is (not (optional? (dissoc bindings (op :preferred)) entry field)))))


(deftest standalone-parser-omission-requires-a-matching-captured-end
  (let [[owner edge outer] (repeatedly 3 random-uuid)
        end (ids/slot-id (ids/fn-id "core.strings" :subs) :end)
        parser (ids/fn-id "web.crud" :_parse-fn-form-effects-strip-colon)
        handler (ids/fn-id "web.crud" :create-entity-handler)
        reader (migration/derived-id :public-reader handler [edge] [end])
        choice (migration/derived-id :callback-envelope-lookup handler [edge] [end])
        operand #(migration/derived-id :callback-envelope-operand choice %)
        direct {:id reader :fn-id handler :public-root true :scope-path [edge]
                :target-path [end] :projection-scope-path [] :projection-path [end]
                :expression-kind "projection" :value-present false}
        seal {:terminal true :target-path [end] :required false :origin-fn-id owner
              :id (migration/derived-id :omitted-callback-input owner edge end)}
        rows {reader direct edge {:fn-id owner :ref-fn-id parser}
              choice {:id choice :fn-id handler :expression-kind "ref" :ref-fn-id callback/selector-id
                      :value-present false :scope-path [edge] :target-path [end]}
              (operand :preferred) {:value end} (operand :secondary) {:value :end}
              (operand :fallback) (dissoc direct :public-root)}
        selected (assoc direct :origin-use-path [outer] :origin-fn-id handler)
        covered? #(#'callback/captured-form-end? {:bindings %1} [outer edge] %2 %3)]
    (is (covered? rows [seal selected] seal))
    (is (not (covered? rows [seal] seal)))
    (is (not (covered? rows [seal selected] (assoc seal :id (random-uuid)))))
    (is (not (covered? rows [seal selected] (assoc seal :description "local seal"))))
    (is (not (covered? (dissoc rows choice) [seal selected] seal)))
    (is (not (covered? (assoc-in rows [(operand :secondary) :value] :start) [seal selected] seal)))))


(deftest optional-delete-default-requires-the-actual-process-and-selector
  (let [handler (ids/fn-id "web.crud" :delete-entity-handler)
        process (ids/fn-id "web.crud" :process-delete-entity)
        [root edge outer] (repeatedly 3 random-uuid)
        via [edge (random-uuid)]
        field (ids/slot-id (ids/fn-id "core.collections" :get) :default)
        id (migration/derived-id :callback-envelope-lookup handler via [field])
        op #(migration/derived-id :callback-envelope-operand id %)
        path #(vector (ids/slot-id callback/selector-id %))
        literal (fn [key value]
                  {:fn-id handler :scope-path (conj via id) :target-path (path key)
                   :expression-kind "value" :value-present true :value value})
        bindings {edge {:ref-fn-id process}
                  id {:fn-id handler :ref-fn-id callback/selector-id :scope-path via :target-path [field]}
                  (op :preferred) (literal :preferred field)
                  (op :secondary) (literal :secondary :default)}
        node {:fn-id callback/selector-id
              :signature-source {:base-fn-id callback/selector-id :root-entry {:fn-id callback/selector-id}
                                 :argument-paths {:fallback (path :fallback)}}}
        entry {:origin-fn-id handler :binding-id (op :fallback)
               :address [[root (conj (into [outer] via) id)] (path :fallback)]}
        optional? #(#'projections/optional-delete-default? {:bindings %} node entry [[root [outer edge]] [field]]
                                                           {:name :default :type :any :required false}
                                                           {:name :fallback :type :any})]
    (is (optional? bindings))
    (is (not (optional? (assoc-in bindings [edge :ref-fn-id] (random-uuid)))))
    (is (not (optional? (assoc-in bindings [(op :secondary) :value] :request))))))
