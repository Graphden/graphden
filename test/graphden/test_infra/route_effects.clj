(ns graphden.test-infra.route-effects
  "The same request-effect budget for the golden app and the linked package set."
  (:require
    [clojure.set :as set]
    [clojure.test :refer [is testing]]
    [graphden.executor.compile-runtime :as cr]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [graphden.web.route-shape :as route-shape]))


;; Routes whose closure legitimately reaches outside the request-level set,
;; each with the reason it is safe. Extending this ledger is a DECISION —
;; the route will 403 for every cloud tenant, so the entry must say why
;; that is acceptable (operator-only surface, or served under the addon's
;; exact-path widening for the platform UI shell).
(def ^:private operator-only
  {:effects #{:io} :why "operator surface — a tenant session is refused (403) by design"})


(def ^:private vault-ops
  {:effects #{:network}
   :why "vault-backed secret write — records `:network`, which no request-level set carries, and the raw write ops (`:vault-put` / `:vault-delete`) are `operator-only!` in a gated execution; only the run-time read (`:vault-get` on the tenant's own org prefix) is open to a tenant"})


(def ^:private outside-the-gate
  {;; Operator scrape endpoints — JVM info (hostname / user via env).
   :metrics {:effects #{:io :env} :why "operator scrape (JVM / env info)"}
   :metrics-prometheus {:effects #{:io :env} :why "operator scrape (JVM / env info)"}
   ;; The UI shell (editor page + its asset bundles) is NOT here any more:
   ;; the shipped baseline is a cached, allow-listed `:shipped-asset` read
   ;; and the override lookup is `:db` — no request path needs `:io`.
   ;; Operate → Assets (system-only on the cloud — a stored-XSS surface):
   ;; these read a CALLER-CHOSEN classpath path, which stays `:io`.
   :api-assets-baseline operator-only
   :partial-asset-edit operator-only
   ;; Services are a dedicated-pod / self-host feature; the reconcile
   ;; endpoint starts / stops supervised threads.
   :api-services-reconcile {:effects #{:process} :why "operator surface — starts/stops supervised service threads; no request-level set carries :process"}
   ;; Raw vault ops.
   :api-secret-delete (update vault-ops :effects conj :io)
   :api-secret-inline-binding vault-ops
   :api-secret-binding-rotate vault-ops
   :api-secret-rotate-value vault-ops})


(defn- route-entry
  [{:keys [name args bind input] :as declaration}]
  (when (and name (or (:path args) (:path bind) (:path input)))
    (let [middleware (get bind [:items :item-1 :map :value :handler])
          handler (route-shape/handler-ref
                    (cond-> declaration middleware (assoc-in [:bind :handler] middleware)))]
      (when (keyword? handler) [name handler]))))


(defn handlers
  [definitions]
  (into (sorted-map) (keep route-entry) definitions))


(defn check!
  [definitions lookup]
  (let [resolved (handlers definitions)
        closure-effects (fn [handler] (or (:effects (lookup handler)) #{}))]
    (doseq [[route handler] resolved]
      (is (some? (lookup handler)) (str route " missing checked handler " handler)))
    (is (< 50 (count resolved)) "the app route table resolved through the package declarations")
    (doseq [[route handler] resolved
            :let [extra (set/difference (closure-effects handler)
                                        cr/cloud-request-allowed-effects)
                  allowed (get-in outside-the-gate [route :effects] #{})]]
      (is (empty? (set/difference extra allowed))
          (str route " (" handler ") reaches " extra
               " — outside cloud-request-allowed-effects "
               cr/cloud-request-allowed-effects
               ". A deployment setting goes through :deploy-config (boot"
               " snapshot), a notification through the alerter; if the route"
               " is genuinely operator-only, add it to the ledger WITH a reason.")))
    (testing "the ledger carries no stale entries"
      (doseq [[route {:keys [effects]}] outside-the-gate
              :let [handler (get resolved route)
                    extra (when handler
                            (set/difference (closure-effects handler)
                                            cr/cloud-request-allowed-effects))]]
        (is handler (str "ledger route " route " no longer exists"))
        (is (= effects extra)
            (str "ledger for " route " says " effects " but the closure reaches " extra))))))


(defn app-definitions
  "Match the package closure of the golden app. Optional packages can
   also use the app.* namespace, so select by manifest membership."
  [{:keys [structured-modules packages]}]
  (let [required (set (loader/resolve-dependencies ["app"]))
        selected (filter #(required (:name %)) packages)]
    (is (= required (set (map :name selected))))
    (mapcat (fn [{:keys [name modules]}]
              (mapcat (fn [module]
                        (let [path (str "resources/packages/" name "/" module "/fns.edn")
                              source (get structured-modules path)]
                          (is (some? source) path)
                          (:fns source))) modules))
            selected)))


(defn check-linked!
  [{:keys [structured-signatures] :as packages}]
  (check! (app-definitions packages)
          (fn [handler]
            (when (qualified-keyword? handler)
              (structured-signatures (ids/fn-id (namespace handler) (name handler)))))))
