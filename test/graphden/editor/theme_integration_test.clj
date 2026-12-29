(ns ^:integration ^:serial graphden.editor.theme-integration-test
  "Normal imported graphs evaluated by the actual HTTP handler and executor."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is use-fixtures]]
    [graphden.crud.entities :as entities]
    [graphden.crud.entities.invalidation :as invalidation]
    [graphden.crud.fn-execution :as execution]
    [graphden.crud.inheritance :as inheritance]
    [graphden.crud.structured-run :as structured]
    [graphden.editor.theme :as theme]
    [graphden.executor.compile-runtime :as runtime]
    [graphden.executor.context :as context]
    [graphden.executor.test-setup :as setup]
    [graphden.input.access :as access]
    [graphden.input.migration :as migration]
    [graphden.packages.records :as records]
    [graphden.packages.sync :as pkg-sync]
    [graphden.storage.postgres.notify :as notify]
    [graphden.storage.protocol.core :as sp]
    [graphden.system.branch-router :as router]
    [graphden.system.init.services]
    [graphden.tenancy.context :as tenancy]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.impls :as impls]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.types.diagnostics :as diagnostics]
    [graphden.versioning.storage.core :as vs]
    [integrant.core :as ig]))


(use-fixtures :once
  (ga/fixture (ns-name *ns*))
  (impls/impls-fixture "storage" "branches"))


(defn- submit
  [id]
  (let [response (ga/exec-route :api-ui-theme-evaluate "/ui/theme/evaluate" :_ui-theme-evaluate-handler
                                {:request-method :post :uri "/api/ui/theme/evaluate"
                                 :headers {"content-type" "application/json"}
                                 :body (json/generate-string {:fn-id (str id) :org "public" :owner "anonymous" :args {}})})]
    {:status (:status response) :body (json/parse-string (:body response) true)}))


(deftest ordinary-import-evaluates-through-http-without-exporting-implementation
  (binding [router/*active-router-override* (atom nil)
            diagnostics/*diagnostics-override* (atom {})]
    (let [ctx (:ctx ga/*bootstrap*)
          graph-ns "test.personal-theme"
          module (edn/read-string (slurp "resources/packages/app/ui-theme-template/fns.edn"))
          id (records/fn-id graph-ns :theme)]
      (binding [tenancy/*current-principal* {:authenticated? true}]
        ((impls/impl-of :sync-fn-defs-branch!)
         {:branch-id (vs/current-branch-id (:storage ctx))
          :fn-defs (mapv #(assoc % :namespace graph-ns :source-namespace (:namespace module)) (:fns module))} ctx))
      (is (= {:status 200
              :body {:ok true :payload {:mode "light" :tokens {:--gd-flow "#2563eb" :--bg "#f8fafc"}
                                        :fonts {} :scale 100}}}
             (submit id)))
      ;; HTTP and direct entry agree; neither requires view-impl or a browser
      ;; plan, and the response contains only the ordinary theme result.
      (is (:ok (theme/evaluate ctx {:fn-id (str id) :org "public" :owner "anonymous"})))
      (is (= {:status 403 :body {:ok false :reason "unavailable"}}
             (submit (random-uuid))))
      ;; Deliberately inconsistent trusted test closures verify the runtime
      ;; backstop, independent of the static purity selection above it.
      (let [plan structured/plan
            evaluate (fn [body]
                       (with-redefs [structured/plan
                                     (fn [current root args]
                                       (let [checked (plan current root args)]
                                         (if (= id root)
                                           (update checked :invoke
                                                   #(with-meta (fn [_ _] (body)) (meta %)))
                                           checked)))]
                         (theme/evaluate ctx {:fn-id (str id) :org "public" :owner "anonymous"})))
            effects (atom [])
            effectful (evaluate #(do (runtime/record-effect! :network)
                                     (swap! effects conj :leaked)
                                     {:tokens {"--bg" "#123"}}))]
        (is (false? (:ok effectful)))
        (is (empty? @effects))
        (let [stopped (promise)
              result (evaluate #(try (Thread/sleep 10000)
                                     {:tokens {"--bg" "#123"}}
                                     (finally (deliver stopped true))))]
          (is (false? (:ok result)))
          (is (not (contains? result :execution-id)))
          (is (true? (deref stopped 3000 :worker-not-cancelled))))))))


(defn- create-theme
  [input]
  (let [response (binding [tenancy/*current-principal* {:authenticated? true}]
                   (ga/exec-route :api-ui-theme-create-template "/ui/theme/create" :_ui-theme-create-handler
                                  {:request-method :post :uri "/api/ui/theme/create"
                                   :headers {"content-type" "application/json"}
                                   :body (json/generate-string input)}))]
    {:status (:status response) :body (json/parse-string (:body response) true)}))


(defn- expect-recovery
  [response]
  (is (= 422 (:status response)))
  (is (= #{:ok :reason :namespace} (set (keys (:body response)))))
  (is (= {:ok false :reason "create-failed"} (select-keys (:body response) [:ok :reason])))
  (is (string? (get-in response [:body :namespace])))
  (get-in response [:body :namespace]))


(deftest create-template-uses-normal-writes-under-existing-parent-or-root
  (binding [router/*active-router-override* (atom nil)
            diagnostics/*diagnostics-override* (atom {})]
    (let [ctx (:ctx ga/*bootstrap*)
          storage (:storage ctx)
          parent (entities/create-entity "ns" {:name "theme-owner" :parent-id nil} ctx)
          before (set (map :id (sp/query-entities storage :ns {})))]
      (doseq [parent-id [(:id parent) nil]]
        (let [result (create-theme {:namespace-id (some-> parent-id str) :owner "anonymous"})
              path (get-in result [:body :namespace])
              added (remove #(contains? before (:id %)) (sp/query-entities storage :ns {}))
              child (first (filter #(and (= parent-id (:parent-id %))
                                         (= (last (str/split (or path "") #"\.")) (:name %))) added))]
          (is (= 200 (:status result)))
          (is (true? (get-in result [:body :ok])))
          (is (string? path))
          (is (re-matches #"(?:theme-owner\.)?theme_[0-9a-f-]{36}" (or path "")))
          (is (some? child))
          (let [rows (sp/query-entities storage :fn {:namespace-id (:id child)})]
            (is (= 8 (count (filter :name rows))))
            (is (every? (set (map :id rows)) (keep :input-type-fn-id rows))))
          (is (= 200 (:status (submit (records/fn-id path :theme)))))))
      (is (= parent (sp/read-entity storage :ns (:id parent)))))))


(deftest create-template-refuses-stale-owner-and-caller-destination-before-writes
  (let [ctx (:ctx ga/*bootstrap*)
        storage (:storage ctx)
        before (set (map :id (sp/query-entities storage :ns {})))]
    (doseq [input [{:namespace-id nil :owner "different-user"}
                   {:namespace-id nil}
                   {:namespace-id "malformed" :owner "anonymous"}
                   {:namespace-id (str (random-uuid)) :owner "anonymous"}
                   {:namespace-id nil :owner "anonymous" :namespace "core"}
                   {:namespace-id nil :owner "anonymous" :fn-defs []}]]
      (is (= {:status 403 :body {:ok false :reason "create-unavailable"}}
             (create-theme input)))
      (is (= before (set (map :id (sp/query-entities storage :ns {}))))))
    ;; The same primitive used by the regular entity API remains the writer;
    ;; a deployment's normal namespace guard can reject root or child creation.
    (with-redefs [entities/create-entity
                  (fn [& _] (throw (ex-info "private grant details" {:type :authz/forbidden})))]
      (is (= {:status 422 :body {:ok false :reason "create-failed"}}
             (create-theme {:namespace-id nil :owner "anonymous"}))))
    (is (= before (set (map :id (sp/query-entities storage :ns {})))))))


(deftest deleting-an-owner-preserves-a-shared-input
  (let [{:keys [ctx storage]} ga/*bootstrap*
        owner {:id (random-uuid) :name "shared-input-source"}
        other {:id (random-uuid) :name "shared-input-consumer"}
        input (migration/input-type-record owner)
        input-id (:id input)]
    (sp/create-entity storage :fn input)
    (doseq [row [owner other]]
      (binding [access/*package-input-types* {(:id row) input-id}]
        (sp/create-entity storage :fn (assoc row :input-type-fn-id input-id))))
    (entities/delete-entity "fn" (:id owner) ctx)
    (is (nil? (sp/read-entity storage :fn (:id owner))))
    (is (= input-id (:input-type-fn-id (sp/read-entity storage :fn (:id other)))))
    (is (some? (sp/read-entity storage :fn input-id)))))


(deftest failed-template-sync-removes-only-new-fns-and-reports-the-reserved-namespace
  (binding [router/*active-router-override* (atom nil)
            diagnostics/*diagnostics-override* (atom {})]
    (let [ctx (:ctx ga/*bootstrap*)
          storage (:storage ctx)
          before-ns (set (map :id (sp/query-entities storage :ns {})))
          before-fns (set (map :id (sp/query-entities storage :fn {})))
          original-sync pkg-sync/sync-graph-bundle!
          partial-import (atom nil)]
      (with-redefs [pkg-sync/sync-graph-bundle!
                    (fn [target defs current]
                      ;; Real namespace + fn rows land before the simulated
                      ;; later storage failure. Rollback must remove these too.
                      (reset! partial-import (original-sync target (vec (take 3 defs)) current))
                      (throw (ex-info "private failed import" {:secret "unreported"})))]
        (expect-recovery (create-theme {:namespace-id nil :owner "anonymous"})))
      (is (= 6 (count (distinct @partial-import))) "Three owners and their private input types")
      (let [added (remove #(contains? before-ns (:id %)) (sp/query-entities storage :ns {}))]
        (is (= 1 (count added)))
        (is (empty? (sp/query-entities storage :fn {:namespace-id (:id (first added))}))))
      (is (= before-fns (set (map :id (sp/query-entities storage :fn {}))))))))


(deftest fn-definition-id-is-the-importers-exact-identity
  (let [ctx (:ctx ga/*bootstrap*)
        evaluate #(installed/execute ctx (ga/fn-id :fn-def-id) {:fn-def %})]
    (is (= (records/fn-id "owner.theme" :theme)
           (evaluate {:namespace "owner.theme" :name :theme :description "ignored"})))
    (is (= (records/fn-id nil :theme) (evaluate {:name :theme})))
    (is (not= (evaluate {:namespace "owner.a" :name :theme})
              (evaluate {:namespace "owner.b" :name :theme})))))


(deftest rollback-preserves-a-concurrent-replacement-identity
  (binding [router/*active-router-override* (atom nil)
            diagnostics/*diagnostics-override* (atom {})]
    (let [storage (:storage (:ctx ga/*bootstrap*))
          original-sync pkg-sync/sync-graph-bundle!
          own-ids (atom [])
          concurrent (atom nil)
          insert-error (atom nil)]
      (with-redefs [pkg-sync/sync-graph-bundle!
                    (fn [target defs current]
                      (let [ids (original-sync target (vec (take 3 defs)) current)
                            first-row (sp/read-entity target :fn (first ids))]
                        (reset! own-ids ids)
                        ;; A second writer removes the just-written fn and
                        ;; recreates its name with a new identity. Live names
                        ;; remain unique; compensation must preserve the new fn.
                        (entities/delete-entity "fn" (first ids) (assoc current :storage target))
                        (try
                          (let [created (sp/create-entity target :fn
                                                          {:id (random-uuid)
                                                           :name (:name first-row)
                                                           :namespace-id (:namespace-id first-row)
                                                           :parent-ids (:parent-ids first-row)})]
                            ;; Compare persisted rows on both sides: create's
                            ;; sparse return omits nullable/version defaults.
                            (reset! concurrent (sp/read-entity target :fn (:id created))))
                          (catch Exception error
                            (reset! insert-error {:message (ex-message error) :data (ex-data error)})))
                        (throw (ex-info "simulated late sync failure" {}))))]
        (expect-recovery (create-theme {:namespace-id nil :owner "anonymous"})))
      (is (nil? @insert-error) (pr-str @insert-error))
      (is (= 6 (count (distinct @own-ids))))
      (is (some? @concurrent))
      (is (every? nil? (map #(sp/read-entity storage :fn %) @own-ids)))
      (is (= @concurrent (sp/read-entity storage :fn (:id @concurrent))))
      (is (some? (sp/read-entity storage :ns (:namespace-id @concurrent)))))))


(defn- buffered-emitter
  "Capture the transport envelope so tests can deliver an echo after a write."
  [events]
  (let [emitter-meta (meta (notify/make-emitter nil))]
    (with-meta
      (fn [event]
        (swap! events conj
               (notify/parse-payload
                 (notify/format-payload
                   (assoc event :emitter (::notify/emitter-id emitter-meta))))))
      emitter-meta)))


(deftest delayed-write-notifications-preserve-theme-snapshot-guard
  (binding [router/*active-router-override* (atom nil)
            diagnostics/*diagnostics-override* (atom {})]
    (let [events (atom [])
          emitter (buffered-emitter events)
          ctx (assoc (:ctx ga/*bootstrap*) :notify-emitter emitter)
          active (router/create-router ctx "_ui-theme-evaluate-handler")
          listener {:callbacks (atom #{})}
          component (ig/init-key :exec/service-reconciler
                                 {:context ctx :packages {:seeded-services []}
                                  :notify-listener listener
                                  :reconcile-fn (fn [& _] nil)
                                  :stop-all-fn (fn [& _] nil)})
          handle (:notify-callback component)
          apply-execute execution/apply-execute]
      (router/set-active-router! active)
      (try
        (binding [ga/*bootstrap* (assoc ga/*bootstrap* :ctx ctx)]
          (let [created (create-theme {:namespace-id nil :owner "anonymous"})
                id (records/fn-id (get-in created [:body :namespace]) :theme)
                input {:fn-id (str id) :org "public" :owner "anonymous"}]
            (is (= 200 (:status created)))
            ;; A real CRUD mutation performs local invalidation before its
            ;; event enters the delayed transport. Replaying that event must
            ;; not invalidate a later, already-current theme evaluation.
            (entities/update-entity "fn" id {:description "updated theme"} ctx)
            (let [event (last @events)
                  child (vs/create-branch! (:storage ctx) "theme-notify-child")
                  child-ctx (router/ctx-for active (:id child))
                  child-before (context/invalidation-epoch child-ctx)
                  before (context/invalidation-epoch ctx)]
              (is (notify/own-event? emitter event))
              (with-redefs [execution/apply-execute
                            (fn [& args]
                              (let [result (apply apply-execute args)]
                                (handle event)
                                result))]
                (is (:ok (theme/evaluate ctx input))))
              (is (= before (context/invalidation-epoch ctx)))
              (is (< child-before (context/invalidation-epoch child-ctx))
                  "own echoes still propagate to cached inheriting branches")
              ;; Foreign and older emitters still invalidate the result.
              (doseq [external [(assoc event :emitter (str (random-uuid)))
                                (dissoc event :emitter)]]
                (with-redefs [execution/apply-execute
                              (fn [& args]
                                (let [result (apply apply-execute args)]
                                  (handle external)
                                  result))]
                  (is (= "graph-changed" (:code (theme/evaluate ctx input)))))))
            ;; A genuine local mutation after execution still discards the
            ;; result even though its future notification is an own echo.
            (with-redefs [execution/apply-execute
                          (fn [& args]
                            (let [result (apply apply-execute args)]
                              (entities/update-entity "fn" id {:description "later write"} ctx)
                              result))]
              (is (= "graph-changed" (:code (theme/evaluate ctx input)))))))
        (finally
          (ig/halt-key! :exec/service-reconciler component))))))


(deftest failed-inheritance-publication-is-repaired-by-its-own-echo
  (binding [tenancy/*current-principal* {:authenticated? true}
            router/*active-router-override* (atom nil)
            diagnostics/*diagnostics-override* (atom {})]
    (let [events (atom [])
          emitter (buffered-emitter events)
          ctx (assoc (:ctx ga/*bootstrap*) :notify-emitter emitter)
          active (router/create-router ctx "_ui-theme-evaluate-handler")
          component (ig/init-key :exec/service-reconciler
                                 {:context ctx :packages {:seeded-services []}
                                  :notify-listener {:callbacks (atom #{})}
                                  :reconcile-fn (fn [& _] nil)
                                  :stop-all-fn (fn [& _] nil)})]
      (router/set-active-router! active)
      (try
        (binding [ga/*bootstrap* (assoc ga/*bootstrap* :ctx ctx)]
          (let [created (create-theme {:namespace-id nil :owner "anonymous"})
                path (get-in created [:body :namespace])
                accent (records/fn-id path :theme-accent-color)
                canvas (records/fn-id path :theme-canvas-color)
                namespace-id (:namespace-id (sp/read-entity (:storage ctx) :fn accent))
                target (setup/create-derived! (:storage ctx) {:id (random-uuid) :name "notification-repair-target"
                                                              :namespace-id namespace-id
                                                              :parent-ids [accent]})
                id (:id target)
                preview (inheritance/preview ctx {:action "reparent" :kind "parent-edge"
                                                  :target-fn-id id :parent-ids [canvas]})
                command (assoc (:request preview) :expected-state (:expected-state preview)
                               :accepted-orphan-binding-ids (:orphan-binding-ids preview))]
            (is (= 200 (:status created)))
            (is (:allowed preview) (pr-str (select-keys preview [:type :reason])))
            (is (= "#2563eb" (installed/execute-branch-local ctx id {})))
            (reset! events [])
            ;; SQL commits, but the local publication fails before touching
            ;; the compiled context. The delayed event must repair that exact
            ;; target despite being stamped with this pod's own emitter id.
            (let [before (context/invalidation-epoch ctx)
                  result (with-redefs [invalidation/invalidate!
                                       (fn [& _] (throw (ex-info "Local publication failed" {})))]
                           (inheritance/apply! ctx command))
                  event (first @events)]
              (is (true? (:committed result)))
              (is (= [:invalidate] (mapv :stage (:publication-warnings result))))
              (is (= [canvas] (:parent-ids (sp/read-entity (:storage ctx) :fn id))))
              (is (= before (context/invalidation-epoch ctx)))
              (is (= 1 (count @events)))
              (is (notify/own-event? emitter event))
              (is (true? (:invalidate-origin? event)))
              ((:notify-callback component) event)
              (is (< before (context/invalidation-epoch ctx)))
              (is (= "#f8fafc" (installed/execute-branch-local ctx id {}))))))
        (finally
          (ig/halt-key! :exec/service-reconciler component))))))
