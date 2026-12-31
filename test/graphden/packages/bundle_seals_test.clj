(ns ^:integration graphden.packages.bundle-seals-test
  "Check occupancy and list continuation through the authenticated graph importer."
  (:require
    [clojure.edn :as edn]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.auth.provider :as auth]
    [graphden.crud.structured-input :as structured]
    [graphden.crud.structured-input-bind :as binding]
    [graphden.crud.structured-input-change :as change]
    [graphden.crud.structured-input-metadata :as metadata]
    [graphden.crud.type-check :as type-check]
    [graphden.input.authoring-principal :as principal]
    [graphden.packages.sync :as pkg-sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.golden-app :as ga]
    [graphden.types.check :as check]))


(use-fixtures :once (ga/fixture (ns-name *ns*)))


(defn- fn-named
  [label]
  (first (sp/query-entities (:storage ga/*bootstrap*) :fn {:name (name label)})))


(defn- sync!
  [& entries]
  (let [token (str (random-uuid))
        ctx (assoc (:ctx ga/*bootstrap*) :auth-provider (auth/single-token-provider token))
        request {:headers {"authorization" (str "Bearer " token)}}]
    (principal/with-standalone-request ctx request
                                       #(pkg-sync/sync-graph-bundle! (:storage ctx) (vec entries) ctx))))


(defn- refusal
  [& definitions]
  (try (apply sync! definitions) nil
       (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))


(defn- scalar
  [label parent bindings]
  {:namespace "seals.t" :name label :parent parent :input-format 2
   :input {:value {:type :any :description "Value to return as-is." :required true}}
   :bind bindings})


(defn- addition
  [label parent tail items]
  {:namespace "seals.t" :name label :parent parent :input-format 2
   :input {:nums {:type [:list :numeric] :description "Vector of numbers to add." :required true}}
   :bind [[:nums [:list-builder {:tail tail :items (mapv #(vector :value %) items)}]]]})


(deftest a-bundle-cannot-override-a-value-an-ancestor-set
  (let [base (scalar :bs-base :core.logic/const [[:value [:value 200]]])
        mid (scalar :bs-mid :seals.t/bs-base [])
        child (scalar :bs-child :seals.t/bs-mid [[:value [:value 404]]])]
    (testing "a transitive conflict rejects the entire bundle"
      (is (= :occupied (refusal base mid child)))
      (is (not-any? fn-named [:bs-base :bs-mid :bs-child])))
    (testing "a free inherited input can be filled"
      (is (seq (sync! (assoc base :bind []) mid child)))
      (is (every? fn-named [:bs-base :bs-mid :bs-child])))
    (testing "a second import cannot silently overwrite a persisted declaration"
      (is (some? (refusal base)))
      (is (fn-named :bs-child)))))


(deftest a-bundle-may-extend-an-open-list
  (let [seed (addition :bs-seed :core.arithmetic/add :closed [1 2])
        more (addition :bs-more :seals.t/bs-seed :append-only [3])]
    (is (= :closed-list-continuation (refusal seed more)))
    (is (not-any? fn-named [:bs-seed :bs-more]))
    (is (seq (sync! (addition :bs-seed :core.arithmetic/add :append-only [1 2]) more)))
    (is (every? fn-named [:bs-seed :bs-more]))))


(deftest a-copy-reuses-an-installed-anonymous-domain
  (let [definition {:namespace "seals.t" :name :nullable-copy :parent :core.logic/coalesce :input-format 2
                    :input {:value {:type :any :description "Primary value, used when truthy; independent of the fallback's type." :required true}
                            :default {:type :any :description "Fallback used when value is nil or false, returned as is including nil." :required true}}
                    :bind [] :configure [[[:value] {:type [:union :null :core.refinements/color]}]]}]
    (is (seq (sync! definition)))
    (is (uuid? (:input-type-fn-id (fn-named :nullable-copy))))))


(deftest editing-a-value-does-not-require-a-valid-empty-intermediate
  (let [definition {:namespace "seals.t" :name :text-choice :parent :core.logic/coalesce :input-format 2
                    :input {:value {:type :any :description "Primary value, used when truthy; independent of the fallback's type." :required true}
                            :default {:type :any :description "Fallback used when value is nil or false, returned as is including nil." :required true}}
                    :return-type :text :bind [[:value [:value nil]] [:default [:value "fallback"]]]}
        _ (sync! definition)
        token (str (random-uuid))
        ctx (assoc (:ctx ga/*bootstrap*) :auth-provider (auth/single-token-provider token))
        storage (:storage ctx)
        owner (:id (fn-named :text-choice))
        row (some #(when (and (:value-present %) (nil? (:value %))) %) (sp/query-entities storage :input-binding {:fn-id owner}))
        command {:fn-id owner :binding-id (:id row) :value "replacement"}]
    (principal/with-standalone-request
      ctx {:headers {"authorization" (str "Bearer " token)}}
      (fn []
        (let [approval (change/preview ctx :edit command)
              result (change/apply! ctx :edit (merge command (select-keys approval [:expected-version :expected-state])))]
          (is (:committed result))
          (is (= (:id row) (:binding-id result)))
          (is (thrown? clojure.lang.ExceptionInfo (change/preview ctx :edit (assoc command :value 42))))
          (is (= "replacement" (:value (sp/read-entity storage :input-binding (:id row))))))))))


(defn- submit-metadata!
  [ctx action command]
  (let [approval (metadata/preview ctx action command)]
    (metadata/apply! ctx action (assoc command :expected-state (:expected-state approval)))))


(deftest local-callback-map-constraint-specializes-only-its-sibling
  (let [definitions (:fns (edn/read-string (slurp "test/fixtures/platform/execution_editor.edn")))
        _ (is (seq (apply sync! definitions)))
        token (str (random-uuid))
        ctx (assoc (:ctx ga/*bootstrap*) :auth-provider (auth/single-token-provider token))
        storage (:storage ctx)
        owner (:id (fn-named :browser-child))
        display (fn [id] (:input (structured/read-subtree-input storage id ctx true)))
        command {:fn-id owner :path ["events"] :previous {}
                 :policy {:type ["map" "keyword" ["fn" {:item "text"} "int" [] ["browser-main"]]]}}]
    (doseq [{:keys [name]} definitions]
      (is (uuid? (:input-type-fn-id (fn-named name))) (str name)))
    (principal/with-standalone-request
      ctx {:headers {"authorization" (str "Bearer " token)}}
      (fn []
        (doseq [[label profiles] [[:server-callback #{:jvm-server}]
                                  [:pure-callback #{:browser-main :jvm-server}]]]
          (is (type-check/record-input-signature! ctx (:id (fn-named label)) nil))
          (is (= profiles (get (check/assemble-fn-type label) 4))))
        (let [initial (display owner)]
          (is (some #(= [:handlers] (:rename-path %)) (:fields initial)) (pr-str initial)))
        (is (:committed (submit-metadata! ctx :rename {:fn-id owner :path ["handlers"] :new-name "events"})))
        (let [saved (submit-metadata! ctx :configure command)
              updated (display owner)
              callback (fn [view] (some #(when (= :handler (:name %)) (:type %)) (:fields view)))]
          (is (uuid? (get-in saved [:policy :type-override-fn-id])))
          (is (= #{:browser-main} (get (callback updated) 4)) (pr-str updated))
          (is (= #{:jvm-server} (get (callback (display (:id (fn-named :server-child)))) 4)))
          (is (= :execution-var (first (get (callback (display (:id (fn-named :wrapper)))) 4))))
          (let [target (:id (fn-named :pure-callback))
                bind {:fn-id owner :path ["handler"] :ref-fn-id target}]
            (is (thrown? clojure.lang.ExceptionInfo
                  (binding/preview ctx (assoc bind :ref-fn-id (:id (fn-named :server-callback))))))
            (let [approval (binding/preview ctx bind)
                  result (binding/bind! ctx (assoc bind :expected-state (:expected-state approval)))
                  current (some #(when (= [:handler] (:path %)) %) (:occupied (display owner)))]
              (is (:committed result))
              (is (= (:binding-id result) (:binding-id current)))
              (is (= target (get-in current [:edit-ref :id])))
              (let [remove-command {:fn-id owner :binding-id (:binding-id result)}
                    preview (change/preview ctx :remove remove-command)]
                (is (:committed (change/apply! ctx :remove
                                               (merge remove-command (select-keys preview [:expected-version :expected-state]))))))))
          (let [switch (-> command
                           (assoc :previous (:policy saved))
                           (assoc-in [:policy :type 2 4] ["jvm-server"]))
                switched (submit-metadata! ctx :configure switch)]
            (is (= #{:jvm-server} (get (callback (display owner)) 4)))
            (is (:committed (submit-metadata! ctx :configure (assoc command :previous (:policy switched) :policy {}))))
            (is (= :execution-var (first (get (callback (display owner)) 4))))))))))
