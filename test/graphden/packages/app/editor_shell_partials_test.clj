(ns ^:integration graphden.packages.app.editor-shell-partials-test
  "Executes the editor's shell partials end-to-end against the golden
   DB (shared fixture: `graphden.test-infra.golden-app`):

   - `/partials/execute-popover` — free-arg scaffold from the
     backend's own `:free-arg-slot-map` (replaced the JS `freeArgsOf`
     re-derivation);
   - `/partials/type-name-datalist` — create-type name autocomplete
     (replaced the client-assembled datalist + hand-copied
     primitives);
   - `/partials/row-actions` root-row ⚙ — service-block reason from
     `:service-blocking-free-args` (regression guard);
   - `/partials/compatible-type-options` — one subtype? sweep
     (replaced the per-name /api/types/compatible fan-out);
   - `/partials/expects-effects-form` — canonical category roster;
   - `/partials/branch-verification` — the review dialog's
     \"Verified on this branch\" digest (tests line + runs list)."
  (:require
    [cheshire.core :as json]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.crud.types-api :as types-api]
    [graphden.executor.compile-runtime :as cr]
    [graphden.executor.context :as exec-ctx]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.test-setup :as setup]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.golden-app :as ga]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.types.core :as types]
    [graphden.util.ns-path :as ns-path]
    [hiccup2.core :as hiccup]))


(use-fixtures :once (ga/fixture (ns-name *ns*)))


(defn- body-of
  [[route path handler] query-params]
  (let [resp (ga/exec-route route path handler {:uri path :request-method :get :query-params query-params})]
    (is (= 200 (:status resp)))
    (:body resp)))


;; ============================================================================
;; /partials/execute-popover
;; ============================================================================

(deftest pure-fn-with-free-args
  (let [body (body-of [:partial-execute-popover "/partials/execute-popover" :_partial-xp-handler]
                      {"fn-id" (str (ga/fn-id :add))})]
    (testing "header names the fn"
      (is (str/includes? body "Run :add")))
    (testing "free-arg host from the backend's free-arg-slot-map"
      (is (str/includes? body "data-slot-name=\"nums\""))
      (is (re-find #"data-slot-id=\"[0-9a-f-]{36}\"" body)))
    (testing "pure fn: no effects banner, Run enabled, persist unlocked"
      (is (not (str/includes? body "execute-effects-warning")))
      (is (not (str/includes? body "execute-confirm-checkbox")))
      (is (not (re-find #"execute-run-btn\"[^>]*disabled" body))))))


(deftest effectful-fn-shell
  ;; `:get-entity` declares `:effects #{:db}` — banner + confirm gate
  ;; + locked persist, Run disabled until the confirm ticks.
  (let [body (body-of [:partial-execute-popover "/partials/execute-popover" :_partial-xp-handler]
                      {"fn-id" (str (ga/fn-id :get-entity))})]
    (is (str/includes? body "execute-effects-warning"))
    (is (str/includes? body "effects-chip-db"))
    (is (str/includes? body "execute-confirm-checkbox"))
    ;; hiccup sorts attrs alphabetically: … disabled … title … type.
    (is (re-find #"execute-run-btn\"[^>]*disabled=\"disabled\"" body)
        "Run starts disabled behind the confirm gate")
    (is (str/includes? body "execute-option-label-locked"))))


(deftest optional-free-args-fold-under-a-disclosure
  ;; `:get`: `coll` / `key` are the required holes; `default` is declared
  ;; `:required false`. The optional one folds under "N optional" so the
  ;; rows to fill in are the rows you see; every row keeps
  ;; `.execute-arg-row` + its mount host either way.
  (let [body (body-of [:partial-execute-popover "/partials/execute-popover" :_partial-xp-handler]
                      {"fn-id" (str (ga/fn-id :get))})]
    (is (str/includes? body "data-slot-name=\"coll\""))
    (is (str/includes? body "execute-optional-args"))
    (is (re-find #"<summary[^>]*>1 optional</summary>" body))
    (is (str/includes? body "data-slot-name=\"default\""))
    (testing "the required rows come BEFORE the fold (auto-focus + the tour helpers take the first field)"
      (is (< (str/index-of body "data-slot-name=\"coll\"")
             (str/index-of body "execute-optional-args"))))
    (testing "an HTTP template's knobs fold: `url` is the row, the rest are optional"
      (let [body (body-of [:partial-execute-popover "/partials/execute-popover" :_partial-xp-handler]
                          {"fn-id" (str (ga/fn-id :http-get))})]
        (is (re-find #"<summary[^>]*>4 optional</summary>" body))
        (is (< (str/index-of body "data-slot-name=\"url\"")
               (str/index-of body "execute-optional-args")))))
    (testing "a fn with only required holes renders no fold"
      (is (not (str/includes? (body-of [:partial-execute-popover "/partials/execute-popover" :_partial-xp-handler]
                                       {"fn-id" (str (ga/fn-id :add))})
                              "execute-optional-args"))))))


(deftest inspector-distinguishes-static-provenance-from-live-captures
  ;; The client mounts checked input rows next to the provenance fragment.
  ;; A registry entry alone cannot establish the enclosing callback scope.
  (let [body (body-of [:partial-inspector-detail "/partials/inspector-detail" :_partial-inspector-detail-handler]
                      {"fn-id" (str (ga/fn-id :web-server))})]
    (is (str/includes? body "Primary parent"))
    (is (str/includes? body ":http-server"))
    (is (not (str/includes? body "gd-insp-captured")))
    (testing "a leaf fn without captures has no such section"
      (is (not (str/includes? (body-of [:partial-inspector-detail "/partials/inspector-detail" :_partial-inspector-detail-handler]
                                       {"fn-id" (str (ga/fn-id :add))})
                              "gd-insp-captured"))))))


(deftest inspector-detail-says-what-descendants-may-do-with-a-slot
  ;; The Bindings row carries the canvas lock badge's line — optional by
  ;; declaration, sealed / list closed / required since — from
  ;; `:_fn-slot-seals` (same walk as `edge-seal-fields`).
  (testing "an optional slot is said to be optional"
    (let [body (body-of [:partial-inspector-detail "/partials/inspector-detail" :_partial-inspector-detail-handler]
                        {"fn-id" (str (ga/fn-id :subs))})]
      (is (str/includes? body "gd-bind-seal"))
      (is (str/includes? body "optional"))))
  (testing "a closed route does not advertise an editable list"
    (let [body (body-of [:partial-inspector-detail "/partials/inspector-detail" :_partial-inspector-detail-handler]
                        {"fn-id" (str (ga/fn-id :health))})]
      (is (str/includes? body "No arguments."))
      (is (not (str/includes? body "free")))))
  (testing "a fn with nothing decided on its slots has no seal line"
    (is (not (str/includes? (body-of [:partial-inspector-detail "/partials/inspector-detail" :_partial-inspector-detail-handler]
                                     {"fn-id" (str (ga/fn-id :add))})
                            "gd-bind-seal")))))


(defn- history-fragment
  [fragment request]
  (let [{:keys [ctx storage]} ga/*bootstrap*
        request (installed/ring-request (assoc request :uri "/partials/execute-history" :request-method :get))
        run #(installed/execute-repeated ctx (ga/fn-id %1) {:request %2} {:request request})]
    (case fragment
      :_list-exec-graph-hash-clause
      (installed/execute ctx (ga/fn-id fragment) {:parsed (run :_list-exec-parsed 7)})
      :_peh-hash-filter-chip (run fragment 4)
      :_peh-secrets-toggle (run fragment 2)
      :_partial-exec-hist-rows
      (let [root (ga/fn-id fragment)
            ready (installed/prepare ctx root)
            paths (for [[path route] (::installed/routes ready)
                        :when (and (:whole-bindable? route) (#{:request :fn-id} (peek path)))]
                    path)]
        (setup/exec-with-storage ctx storage root
                                 (reduce #(assoc-in %1 %2 (if (= :request (peek %2)) request (ga/fn-id :add))) {} paths))))))


(deftest execute-history-graph-anchor-filter
  ;; `?graph-hash=H` narrows the API's SQL to one resolved graph and
  ;; renders the strip's active ⌗ chip; absent → the always-true clause
  ;; and no chip.
  (let [run history-fragment
        plain-req {:query-params {"fn-id" (str (ga/fn-id :add))}}
        anchor (str/join (repeat 4 "abcdef0123456789"))
        anchored-req {:query-params {"fn-id" (str (ga/fn-id :add)) "graph-hash" anchor}}
        junk-req {:query-params {"fn-id" (str (ga/fn-id :add)) "graph-hash" "abc"}}]
    (is (= [:= 1 1] (run :_list-exec-graph-hash-clause plain-req)))
    (is (= [:= 1 1] (run :_list-exec-graph-hash-clause junk-req))
        "a value that is not a full SHA-256 hex is ignored, not queried (and cannot trip the chip's substring)")
    (is (= [:= :graph-hash anchor] (run :_list-exec-graph-hash-clause anchored-req)))
    (is (str/includes? (str (hiccup/html (run :_peh-hash-filter-chip plain-req))) "hidden"))
    (let [chip (str (hiccup/html (run :_peh-hash-filter-chip anchored-req)))]
      (is (str/includes? chip "execute-history-hash-active"))
      (is (str/includes? chip "⌗abcdef01")))
    (testing "the whole panel honours the param"
      (let [body (body-of [:partial-execute-history "/partials/execute-history" :_partial-execute-history-handler]
                          {"fn-id" (str (ga/fn-id :add)) "graph-hash" anchor})]
        (is (str/includes? body "execute-history-panel"))
        (is (str/includes? body "execute-history-hash-active"))))))


(deftest execute-history-secret-flows-chip
  ;; The rollup strip's chip and the row filter, executed as fn-defs
  ;; (the whole panel also reads the usage rollups, which the golden
  ;; fixture does not carry): `?secrets=1` renders the chip active and
  ;; narrows the rows to the audit-trail ones.
  (let [run history-fragment
        plain-req {:query-params {"fn-id" (str (ga/fn-id :add))}}
        only-req {:query-params {"fn-id" (str (ga/fn-id :add)) "secrets" "1"}}
        plain (str (hiccup/html (run :_peh-secrets-toggle plain-req)))
        only (str (hiccup/html (run :_peh-secrets-toggle only-req)))]
    (is (str/includes? plain "execute-history-secrets-toggle"))
    (is (not (str/includes? plain "execute-history-secrets-toggle-active")))
    (is (str/includes? plain "data-secrets=\"0\""))
    (is (str/includes? only "execute-history-secrets-toggle-active"))
    (is (str/includes? only "data-secrets=\"1\""))
    (testing "the row filter keeps only touched-secret rows"
      (is (= [] (run :_partial-exec-hist-rows only-req))
          "no run of :add ever touched a secret"))
    (testing "the whole panel renders through its handler, chip and all (the golden carries usage-stat)"
      (let [body (body-of [:partial-execute-history "/partials/execute-history" :_partial-execute-history-handler]
                          {"fn-id" (str (ga/fn-id :add)) "secrets" "1"})]
        (is (str/includes? body "execute-history-panel"))
        (is (str/includes? body "execute-history-secrets-toggle-active"))
        (is (str/includes? body "execute-history-stats"))))))


(deftest missing-or-unknown-fn-id-degrades
  ;; `parse-uuid` swallows malformed input to nil; the shell degrades
  ;; to the anonymous header instead of erroring.
  (doseq [params [{} {"fn-id" "not-a-uuid"}]]
    (let [body (body-of [:partial-execute-popover "/partials/execute-popover" :_partial-xp-handler] params)]
      (is (str/includes? body "Run :(anonymous)"))
      (is (str/includes? body "execute-no-args-note")))))


;; ============================================================================
;; /partials/type-name-datalist
;; ============================================================================

(deftest type-name-datalist
  (let [body (body-of [:partial-type-name-datalist "/partials/type-name-datalist" :_partial-tnd-handler] {})]
    (is (str/includes? body "id=\"type-create-typename-list\""))
    (testing "primitives present with the primitive label"
      (is (str/includes? body "value=\"int\""))
      (is (str/includes? body "label=\"primitive\"")))
    (testing "a named refinement type-row present with its kind"
      (is (str/includes? body "value=\"positive-int\""))
      (is (str/includes? body "label=\"refinement\"")))))


;; ============================================================================
;; /partials/row-actions — root-row ⚙ service-block reason
;; ============================================================================

(deftest row-actions-service-block-reason-server-computed
  ;; The root-row context's ⚙ disabled-with-reason state comes from
  ;; `:service-blocking-free-args` INSIDE the partial now — no
  ;; `service-blocked-reason` query param. Regression guard for the
  ;; window where the client's deleted `freeArgsOf` mirror left the
  ;; reason permanently null.
  (let [render (fn [fn-name]
                 (body-of [:partial-row-actions "/partials/row-actions" :_partial-row-actions-handler]
                          {"fn-id" (str (ga/fn-id fn-name))
                           "context" "root-row"}))]
    ;; hiccup escapes the apostrophe (`Can&apos;t`) — match past it.
    (testing "fn with service-blocking free args → disabled + reason"
      (let [body (render :add)]
        (is (str/includes? body "make a service — fn has free args: :nums"))
        (is (str/includes? body "action-icon-disabled"))))
    (testing "startable fn → enabled, no reason"
      (let [body (render :web-server)]
        (is (not (str/includes? body "make a service")))))))


;; ============================================================================
;; /partials/compatible-type-options
;; ============================================================================

(deftest compatible-type-options-partial
  ;; One server-side subtype? sweep replaces the editor's per-name
  ;; /api/types/compatible fan-out. expected=:int → primitives mode
  ;; includes :int itself; type-row mode lists only named narrowings
  ;; (e.g. :positive-int, :port); `current` is excluded server-side.
  (testing "primitives included on demand"
    (let [body (body-of [:partial-compatible-type-options "/partials/compatible-type-options" :_partial-cto-handler]
                        {"expected" "\"int\"" "primitives" "true"})]
      (is (str/includes? body "value=\"int\""))
      (is (str/includes? body "value=\"positive-int\""))
      (is (not (str/includes? body "value=\"text\"")))))
  (testing "type-rows only by default + current excluded"
    (let [body (body-of [:partial-compatible-type-options "/partials/compatible-type-options" :_partial-cto-handler]
                        {"expected" "\"int\"" "current" "positive-int"})]
      (is (not (str/includes? body "value=\"int\"")))
      (is (not (str/includes? body "value=\"positive-int\"")))
      (is (str/includes? body "value=\"port\""))))
  (testing "no compatible types and no current → placeholder"
    (let [body (body-of [:partial-compatible-type-options "/partials/compatible-type-options" :_partial-cto-handler] {"expected" "\"never\""})]
      (is (str/includes? body "no compatible types"))))
  (testing "PRESENT-but-malformed `expected` JSON degrades to the empty-select placeholder, not a 500"
    ;; `%7B` / a bare `{` is present but not valid JSON — `:parse-json`
    ;; throws, the `:try` in `:_cto-expected` swallows it to nil, and the
    ;; fragment renders the placeholder. `body-of` asserts status 200.
    (let [body (body-of [:partial-compatible-type-options "/partials/compatible-type-options" :_partial-cto-handler] {"expected" "{"})]
      (is (str/includes? body "no compatible types")))))


(deftest private-type-twins-roundtrip-through-both-picker-partials
  (let [{:keys [ctx storage]} ga/*bootstrap*
        suffix (str (random-uuid))
        bare (str "_picker-local-" suffix)
        namespaces (mapv (fn [n] (sp/create-entity storage :ns {:name (str n suffix)}))
                         ["picker-a-" "picker-b-" "picker@1-0-0-"])
        rows (mapv (fn [n]
                     (sp/create-entity storage :fn
                                       {:name bare :namespace-id (:id n)
                                        :base-fn-id (get setup/primitive-fn-ids :int)
                                        :constraint [:>= 0]}))
                   (cons nil namespaces))
        spellings (mapv #(str (or (:name %) "") "/" bare) (cons nil namespaces))]
    (exec-ctx/invalidate-graph-cache! ctx (mapv :id rows))
    (cr/register-type-aliases-from-db!
      (types-api/cached-or-load-graph ctx) ::picker-roundtrip
      (ns-path/path-map (sp/query-entities storage :ns {})))
    (let [datalist (body-of [:partial-type-name-datalist "/partials/type-name-datalist" :_partial-tnd-handler] {})
          compatible (body-of [:partial-compatible-type-options "/partials/compatible-type-options" :_partial-cto-handler]
                              {"expected" "\"int\"" "primitives" "true"})]
      (is (str/includes? compatible "value=\"int\""))
      (doseq [spelling spellings]
        (is (str/includes? datalist (str "value=\"" spelling "\"")))
        (is (str/includes? compatible (str "value=\"" spelling "\""))))
      (is (not (str/includes? datalist (str "value=\"" bare "\"")))))
    (doseq [[spelling target] (map vector spellings rows)]
      (let [create (fn [route path handler body]
                     (-> (ga/exec-route route path handler
                                        {:request-method :post :headers {"content-type" "application/json"}
                                         :uri (str "/api/types" path) :body (json/generate-string body)})
                         :body (json/parse-string true)))
            list-result (create :api-types-list "/list" :types-create-list-handler
                                {:name (str "picker-list-" (random-uuid))
                                 :element-type spelling})
            record-result (create :api-types-record "/record" :types-create-record-handler
                                  {:name (str "picker-record-" (random-uuid))
                                   :fields [{:name "item" :type spelling}]})]
        (is (true? (:ok list-result)) (pr-str list-result))
        (is (true? (:ok record-result)) (pr-str record-result))
        (when (and (:ok list-result) (:ok record-result))
          (is (= (:id target)
                 (:element-fn-id (sp/read-entity storage :fn
                                                 (java.util.UUID/fromString (:id list-result))))))
          (let [record-id (java.util.UUID/fromString (:id record-result))
                junction (first (sp/query-entities storage :fn-slot {:fn-id record-id}))]
            (is (= (:id target)
                   (:type-fn-id (sp/read-entity storage :slot (:slot-id junction)))))))))))


;; ============================================================================
;; /partials/expects-effects-form
;; ============================================================================

(deftest expects-effects-form-partial
  ;; The category roster comes from the canonical
  ;; known-effect-categories set — the old client grid listed six and
  ;; made :process / :raw-sql undeclarable through the UI.
  (testing "no-contract fn: none-mode checked, full roster disabled"
    (let [body (body-of [:partial-expects-effects-form "/partials/expects-effects-form" :_partial-eef-handler]
                        {"fn-id" (str (ga/fn-id :add))})]
      ;; Roster = the FULL canonical vocabulary — every recordable
      ;; category is declarable (the :state recordable-but-
      ;; undeclarable split is the bug this pins against).
      (doseq [category (sort (map name types/known-effect-categories))]
        (is (str/includes? body (str "value=\"" category "\""))
            (str category " offered")))
      (is (re-find #"checked=\"checked\"[^>]*value=\"none\"" body)
          "no-contract mode pre-selected (hiccup sorts attrs alphabetically)")
      (is (str/includes? body "disabled")
          "checkboxes disabled while no contract"))))


(deftest effect-descriptions-cover-the-vocabulary
  ;; `:_effect-descriptions` (graph) must describe EXACTLY the
  ;; canonical vocabulary — a recordable category without a row falls
  ;; to the generic popover text (`:state` was exactly that), and a
  ;; stale row would document a retired category. Pure EDN read, no
  ;; HTTP.
  (let [table (->> (io/resource "packages/app/editor/fns.edn")
                   slurp edn/read-string :fns
                   (some #(when (= :_effect-descriptions (:name %)) %)))
        keys* (set (map keyword (keys (get-in table [:bind :value 1]))))]
    (is (= types/known-effect-categories keys*)
        "one row per canonical effect category, no extras")))


(deftest every-rule-owner-has-a-narrative
  ;; Audit-3 drift guard: the narrative roster is hand-maintained; a
  ;; NEW rule (or a newly-polymorphic base-fn declaration) added
  ;; without a narrative previously passed both hand-side checks. The
  ;; golden registry is live here, so derive the owner set the exact
  ;; way registry/rule-owner-info-of-id does — base-fn entries (no
  ;; :primary-parent) carrying a hand :return-type-rule or a
  ;; var-carrying :return — and require narrative coverage for each.
  (let [narratives (->> (io/resource "packages/app/editor-provenance/fns.edn")
                        slurp edn/read-string :fns
                        (some #(when (= :_rtr-narratives (:name %)) %))
                        :bind :value second keys (map keyword) set)
        owners (into #{}
                     (keep (fn [[n entry]]
                             (when (and (nil? (:primary-parent entry))
                                        (or (:return-type-rule entry)
                                            (types/type-any? types/type-var?
                                                             (:return entry))))
                               n)))
                     (registry/rich-types-snapshot))]
    (is (seq owners) "derived owner set is non-empty")
    (doseq [o owners]
      (is (contains? narratives o)
          (str o " owns a return narrowing but has no narrative")))))


;; ============================================================================
;; static scaffold sanity
;; ============================================================================

(deftest static-scaffold-parts
  (let [body (body-of [:partial-execute-popover "/partials/execute-popover" :_partial-xp-handler] {"fn-id" (str (ga/fn-id :add))})]
    (doseq [marker ["execute-popover-header" "execute-popover-body"
                    "execute-options-row" "execute-action-bar"
                    "execute-run-btn" "execute-cancel-btn"
                    "execute-result-host"]]
      (is (str/includes? body marker) (str marker " present")))
    ;; The pane lives in the inspector's Runs tab now — no close button,
    ;; and the history list is mounted below the form by the client, not
    ;; toggled from the header.
    (doseq [marker ["execute-popover-close" "execute-history-toggle"
                    "execute-history-host"]]
      (is (not (str/includes? body marker)) (str marker " retired")))))


(deftest branch-verification-digest
  (testing "the digest renders on a branch with nothing run: tests line + the empty-runs note"
    (let [body (body-of [:partial-branch-verification "/partials/branch-verification" :_partial-branch-verification-handler] {})]
      (is (str/includes? body "class=\"bd-verif\""))
      (is (re-find #"Tests: \d+ on this branch — \d+ passed, \d+ failed, \d+ never ran" body))
      (is (or (str/includes? body "bd-verif-runs") (str/includes? body "bd-verif-empty"))
          "either the runs list or its empty note"))))


(deftest inspector-overview-carries-the-fn-row-flags
  ;; Compact cards (the default) hide the return-type strip and its λ chip,
  ;; so the Overview is where every reader sees — and an owner sets — the
  ;; two fn-row flags. Rows carry `data-action` for editor-inspector.js.
  (testing "a fn under a sticky-local ancestor: inherited, seed named; no lambda-params → derived"
    (let [body (body-of [:partial-inspector-overview "/partials/inspector-overview" :_partial-inspector-overview-handler]
                        {"fn-id" (str (ga/fn-id :web-server))})]
      (is (str/includes? body "data-action=\"lambda-params\""))
      (is (str/includes? body "λ derived"))
      (is (str/includes? body "data-action=\"branch-local\""))
      (is (str/includes? body "data-state=\"inherited\""))
      (is (str/includes? body "branch-local — inherited from http-server"))))
  (testing "Returns and Effects are flag rows too — compact cards hide both strips"
    (let [body (body-of [:partial-inspector-overview "/partials/inspector-overview" :_partial-inspector-overview-handler]
                        {"fn-id" (str (ga/fn-id :web-server))})]
      (is (str/includes? body "data-action=\"return-type\""))
      (is (str/includes? body "data-action=\"expects-effects\""))
      (is (re-find #"data-effect=\"io\"" body) "each effect chip names its effect for the explainer")))
  (testing "a fn whose return type a base-fn rule computes carries the ↳ provenance button"
    (let [body (body-of [:partial-inspector-overview "/partials/inspector-overview" :_partial-inspector-overview-handler]
                        {"fn-id" (str (ga/fn-id :json-ok-response))})]
      (is (str/includes? body "gd-insp-rt-rule") body)))
  (testing "a declared lambda-params list is printed in order"
    (let [body (body-of [:partial-inspector-overview "/partials/inspector-overview" :_partial-inspector-overview-handler]
                        {"fn-id" (str (ga/fn-id :list-fn-versions-handler))})]
      (is (str/includes? body "λ storage-query, request, default"))
      (is (str/includes? body "merges across branches"))))
  (testing "a base-fn carries neither row"
    (let [body (body-of [:partial-inspector-overview "/partials/inspector-overview" :_partial-inspector-overview-handler]
                        {"fn-id" (str (ga/fn-id :add))})]
      (is (not (str/includes? body "data-action=\"lambda-params\""))))))


(deftest fn-picker-incompat-explains-with-what-was-compared
  ;; A callable slot admits by the candidate's SIGNATURE; the explainer
  ;; used to print its return type under "Got" — a type the check never
  ;; looked at (a Ring wrap showed `{:status … :body …}` against
  ;; `[:fn {:request …} …]`). A value slot still shows the return.
  (let [callable-slot "[\"fn\",{\"request\":\"ring-request-shape\"},\"ring-response-shape\"]"
        got-of (fn [body]
                 (second (re-find #"mismatch-row-got.*?mismatch-explainer-value\">([^<]*)<" body)))]
    (testing "a callable slot: Got is the candidate's [:fn …] shape"
      (let [body (body-of [:partial-fn-picker-incompat "/partials/fn-picker-incompat" :_partial-fn-picker-incompat-handler]
                          {"expected" callable-slot
                           "candidate-fn-id" (str (ga/fn-id :text-ok-response))})
            got (got-of body)]
        (is (str/starts-with? (str got) "[:fn ")
            (str "Got names the signature, not the return (got: " got ")"))
        (is (str/includes? (str got) ":body") "…with the callee's own args")))
    (testing "a value slot: Got is the candidate's return type"
      (let [body (body-of [:partial-fn-picker-incompat "/partials/fn-picker-incompat" :_partial-fn-picker-incompat-handler]
                          {"expected" "\"int\""
                           "candidate-fn-id" (str (ga/fn-id :str-upper))})
            got (got-of body)]
        (is (= ":text" (str got)) (str "got: " got))))))
