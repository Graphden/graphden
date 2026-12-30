(ns graphden.packages.app.tour-content-test
  "Contract tests for the interactive tutorial's lesson scripts
   (`:_tour-lessons` in `resources/packages/app/tour/fns.edn`).

   Lessons are DATA. The editor reads the public rows at `GET /api/tour`.
   A `:check {:kind …}` typo, a `:creates {:type …}` the client cannot
   clean up, an unknown capability or a duplicate reading-order entry
   can leave a reader stuck. These fast structural checks complement
   browser walkthroughs, including lessons whose organization capabilities
   may be unavailable in a particular deployment.

   Pure EDN — no loader, no HTTP, no browser. The vocabularies below
   mirror `editor-tour-checks.js` (`_tourCheckPasses`),
   `editor-tour-cleanup.js` (`_tourSurvivors` / the delete pass) and
   `editor-tour-picker.js` (`REQUIRE_SIGNALS`); adding a kind means
   adding it in BOTH places, which is the point of the test."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]))


(def ^:private check-kinds
  "Every `:check :kind` `_tourCheckPasses` implements. `manual` is the
   reader's own Next button — no predicate."
  #{"service-state" "queue-state" "ui-component" "execution-trace" "manual" "fn-exists" "fn-parent" "ns-exists" "binding-bound" "binding-value"
    "binding-flag" "fn-sibling-variation" "bindings-count" "list-items" "selected" "on-branch" "arg-named" "expanded"
    "dom" "dom-absent" "input-value" "result-value" "binding-absent" "list-first" "list-values" "fn-field"
    "graph-view-filters" "graph-view-applied" "review-comment" "created-branch" "app-route-created"
    "owned-entity" "organization-change" "package-published" "package-pin" "package-reference" "package-run" "structured-input-path"
    "token-created" "token-execute-denied" "token-revoked" "token-form-scopes"})


(def ^:private creates-types
  "Every `:creates :type` the cleanup pass can both REPORT and delete."
  #{"fn" "ns" "branch" "package-version" "http-publication" "api-token" "app-route" "service" "queue-message"})


(def ^:private require-signals
  "Named conditions checked in the public payload or by REQUIRE_SIGNALS in
   the picker."
  #{"services" "assets" "org" "package-lifecycle" "temporary-http"
    "api-tokens" "personal-ui-graphs" "handler-preview" "structured-input-run"})


(def ^:private known-capabilities
  "Capabilities the tenancy addon grants; a `:requires` outside the
   signal set is looked up through `window.graphdenHasCap`."
  #{"manage-users" "manage-grants" "manage-roles" "manage-apps"
    "publish-packages"})


(defn- payload
  []
  (let [content (-> (io/resource "packages/app/tour/fns.edn") slurp edn/read-string)
        tour (some #(when (= :_tour-lessons (:name %)) %) (:fns content))
        [op lessons] (get-in tour [:bind :value])]
    (when (= :value op) lessons)))


(defn- entries
  "Every catalogue row — toured lessons AND the text-only ones."
  []
  (:lessons (payload)))


(defn- lessons
  "The toured lessons — the rows with steps."
  []
  (filter :steps (entries)))


(defn- text-only
  []
  (remove :steps (entries)))


(deftest lesson-scripts-are-well-formed
  (let [ls (lessons)
        all (entries)]
    (testing "the payload is there at all"
      (is (seq ls) "`:_tour-lessons` carries lessons")
      (is (every? :id all) "every row has an id")
      (is (= (count all) (count (distinct (map :id all)))) "ids are unique")
      (is (= (count all) (count (distinct (map :slug all)))) "slugs are unique"))

    (testing "every row says what its written lesson adds, and knows where the text is"
      ;; `:reads` is the hand-over from the steps to the text — shown on the
      ;; last step and on a ✓ done / text-only row. A blank one tells the
      ;; reader nothing about why they would open the text.
      (is (string? (get-in (payload) [:text :base])) "`:text :base` names where the written lessons are served")
      (doseq [l all]
        (is (not (str/blank? (:reads l))) (str "lesson " (:id l) " has :reads"))))

    (testing "a text-only row is a pointer, not a lesson: no steps, no edition, and a file to point at"
      (doseq [l (text-only)]
        (is (true? (:text-only? l)) (str "lesson " (:id l) " without steps is flagged :text-only?"))
        (is (nil? (:version l)) (str "lesson " (:id l) " carries no edition — nothing to finish"))
        (is (not (str/blank? (:title l))) (str "lesson " (:id l) " has a title"))
        (is (not (str/blank? (:chapter l))) (str "lesson " (:id l) " has a chapter"))
        (is (java.io.File/.exists (io/file (str "docs/tutorial/" (:id l) "-" (:slug l) ".md")))
            (str "lesson " (:id l) ": docs/tutorial/" (:id l) "-" (:slug l) ".md is the written lesson")))
      (doseq [l ls]
        (is (not (:text-only? l)) (str "lesson " (:id l) " has steps and is not text-only"))))

    (testing "every lesson has a title, a chapter, an edition and at least one step"
      (doseq [l ls]
        (is (not (str/blank? (:title l))) (str "lesson " (:id l) " has a title"))
        (is (not (str/blank? (:chapter l))) (str "lesson " (:id l) " has a chapter"))
        ;; The edition is what tells a reader who finished the lesson that it
        ;; changed under them (the catalogue's "updated" chip, the menu count);
        ;; `bb tour-versions-check` makes sure it MOVES when the steps do.
        (is (and (integer? (:version l)) (pos? (:version l)))
            (str "lesson " (:id l) " has a positive-integer :version"))
        ;; The slug is the lesson's identity (the reader's ✓ is keyed by it,
        ;; so a renumber moves nobody's progress) and it IS the written
        ;; lesson's file name — one fact, checked here against the disk.
        (is (and (string? (:slug l)) (re-matches #"[a-z0-9]+(?:-[a-z0-9]+)*" (:slug l)))
            (str "lesson " (:id l) " has a kebab-case :slug"))
        (is (java.io.File/.exists (io/file (str "docs/tutorial/" (:id l) "-" (:slug l) ".md")))
            (str "lesson " (:id l) ": docs/tutorial/" (:id l) "-" (:slug l) ".md is the written lesson"))
        (is (seq (:steps l)) (str "lesson " (:id l) " has steps"))))

    (testing "every step has prose — an empty popover is a dead end"
      (doseq [l ls, s (:steps l)]
        (is (not (str/blank? (:title s)))
            (str "lesson " (:id l) " step titles are non-blank"))
        (is (not (str/blank? (:body s)))
            (str "lesson " (:id l) " step bodies are non-blank"))))))


(deftest step-checks-use-the-implemented-vocabulary
  (doseq [l (lessons), s (:steps l)]
    (let [kind (get-in s [:check :kind])]
      (when (str/includes? (:body s) "[[Next]]")
        (is (and (= "manual" kind) (not= s (last (:steps l))))
            (str "lesson " (:id l) " / “" (:title s) "” directs the reader to an unavailable Next button")))
      (is (contains? check-kinds kind)
          (str "lesson " (:id l) " / “" (:title s) "”: :check kind " (pr-str kind)
               " is not implemented by _tourCheckPasses " (pr-str check-kinds)))
      ;; A check that needs an argument and doesn't get one can never pass.
      (case kind
        ("fn-exists" "selected" "on-branch" "expanded" "created-branch" "app-route-created")
        (is (some? (get-in s [:check :name]))
            (str "lesson " (:id l) " / “" (:title s) "”: " kind " needs :name"))
        "execution-trace"
        (is (and (not (str/blank? (get-in s [:check :name])))
                 (boolean? (get-in s [:check :values])))
            (str "lesson " (:id l) " / “" (:title s) "”: execution-trace needs :name + boolean :values"))
        "ui-component"
        (let [check (:check s)
              action (:action check)]
          (is (contains? #{"created" "open" "literal" "menu-local" "home-last"
                           "personalized" "personal-open" "personal-theme" "retained-open"} action)
              "UI component checks need an implemented action")
          (when (contains? #{"open" "personal-open" "retained-open"} action)
            (is (contains? #{"configuration-id" "theme-id" "menu-id" "menu-update-id" "picker-id"} (:root check))
                "Open checks use a manifest root identity"))
          (when (contains? #{"personalized" "personal-open" "personal-theme"} action)
            (is (contains? #{"account-menu" "fn-picker"} (:component check))
                "Personal checks name the supported component"))
          (when (= action "personal-theme")
            (is (every? #(and (string? %) (not (str/blank? %))) [(:accent check) (:background check)])
                "Theme checks name the expected literal colors"))
          (when (contains? #{"literal" "menu-local" "home-last"} action)
            (is (and (contains? #{"theme" "menu" "picker"} (:group check))
                     (not (str/blank? (:name check))) (not (str/blank? (:slot check))))
                "Mutation checks identify an owned namespace, function and slot"))
          (when (contains? #{"literal" "menu-local"} action)
            (is (string? (:value check)) "Value checks require the actual expected literal"))
          (when (= action "menu-local")
            (is (string? (:canvas check)) "Local menu edits must preserve the shared canvas color")))
        "fn-parent"
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :parent])))
            (str "lesson " (:id l) " / “" (:title s) "”: fn-parent needs :name + :parent"))
        "fn-sibling-variation"
        (is (every? #(not (str/blank? (get-in s [:check %]))) [:name :source :variation])
            (str "lesson " (:id l) " / “" (:title s) "”: fn-sibling-variation needs :name + :source + :variation"))
        "binding-flag"
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :slot]))
                 (contains? #{"terminal" "list-closed" "required" "list-append"} (get-in s [:check :field]))
                 (boolean? (get-in s [:check :value])))
            (str "lesson " (:id l) " / “" (:title s) "”: binding-flag needs :name + :slot + supported :field + boolean :value"))
        ("binding-bound" "binding-value")
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :slot])))
            (str "lesson " (:id l) " / “" (:title s) "”: " kind " needs :name + :slot"))
        "list-items"
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :slot]))
                 (pos-int? (get-in s [:check :count])))
            (str "lesson " (:id l) " / “" (:title s) "”: list-items needs :name + :slot + :count"))
        "binding-absent"
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :slot])))
            (str "lesson " (:id l) " / “" (:title s) "”: binding-absent needs :name + :slot"))
        "list-values"
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :slot]))
                 (vector? (get-in s [:check :values])))
            (str "lesson " (:id l) " / “" (:title s) "”: list-values needs :name + :slot + :values"))
        "list-first"
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :slot]))
                 (contains? (:check s) :value))
            (str "lesson " (:id l) " / “" (:title s) "”: list-first needs :name + :slot + :value"))
        "fn-field"
        (is (and (some? (get-in s [:check :name])) (some? (get-in s [:check :field]))
                 (contains? (:check s) :value))
            (str "lesson " (:id l) " / “" (:title s) "”: fn-field needs :name + :field + :value"))
        ("dom" "dom-absent")
        (is (not (str/blank? (get-in s [:check :selector])))
            (str "lesson " (:id l) " / “" (:title s) "”: " kind " needs :selector"))
        "input-value"
        (is (and (not (str/blank? (get-in s [:check :selector])))
                 (string? (get-in s [:check :value])))
            (str "lesson " (:id l) " / “" (:title s) "”: input-value needs :selector + a string :value"))
        "graph-view-filters"
        (is (and (string? (get-in s [:check :name]))
                 (map? (get-in s [:check :filters]))
                 (seq (get-in s [:check :filters])))
            (str "lesson " (:id l) ": graph-view-filters needs name and expected axes"))
        "graph-view-applied"
        (is (string? (get-in s [:check :name]))
            (str "lesson " (:id l) ": graph-view-applied needs the owned view name"))
        "result-value"
        (let [{:keys [name] :as check} (:check s)]
          (is (and (contains? check :value)
                   (or (not (contains? check :name)) (and (string? name) (not (str/blank? name)))))
              (str "lesson " (:id l) " / “" (:title s) "”: result-value needs :value and an optional function name")))
        "structured-input-path"
        (let [{:keys [name path state reference-inputs?] record-target? :record? :as check} (:check s)]
          (is (and (string? name) (not (str/blank? name))
                   (vector? path) (<= 1 (count path) 64)
                   (every? #(and (string? %) (not (str/blank? %))) path)
                   (contains? #{"remaining" "occupied"} state)
                   (or (not (contains? check :value)) (= state "occupied"))
                   (or (not (contains? check :policy))
                       (and (map? (:policy check)) (seq (:policy check))
                            (every? #{:required :terminal} (keys (:policy check)))
                            (every? true? (vals (:policy check)))))
                   (or (not (contains? check :record?)) (boolean? record-target?))
                   (or (not (contains? check :reference-inputs?))
                       (and (= state "occupied") (boolean? reference-inputs?))))
              (str "lesson " (:id l) " / “" (:title s) "”: structured-input-path needs a name, path and state")))
        "owned-entity"
        (is (and (contains? #{"ns" "fn"} (get-in s [:check :type]))
                 (not (str/blank? (get-in s [:check :name]))))
            "owned-entity needs a supported type and name")
        "organization-change"
        (let [{:keys [resource state]} (:check s)]
          (is (#{"invite" "grant" "role"} resource))
          (is (or (#{"created" "revoked"} state)
                  (and (= "role" resource) (#{"assigned" "unassigned"} state)))))
        ("package-published" "package-pin")
        (is (and (not (str/blank? (get-in s [:check :name])))
                 (not (str/blank? (get-in s [:check :version]))))
            "package receipt check needs an exact name and version")
        "package-reference"
        (is (and (every? #(not (str/blank? (get-in s [:check %]))) [:name :version :owner :fn])
                 (seq (get-in s [:check :path]))
                 (every? #(and (string? %) (not (str/blank? %))) (get-in s [:check :path])))
            "package-reference needs coordinates and the owning use site")
        "package-run"
        (is (and (not (str/blank? (get-in s [:check :name]))) (contains? (:check s) :value))
            "package-run needs the owned function name and observed value")
        "token-created"
        (is (and (not (str/blank? (get-in s [:check :name])))
                 (= "write" (get-in s [:check :scopes]))
                 (= 7 (get-in s [:check :ttl-days])))
            "token-created needs the owned label, restricted scopes and bounded expiry")
        "token-form-scopes"
        (is (= "write" (get-in s [:check :scopes])) "Token scope exercise keeps only write")
        ("token-execute-denied" "token-revoked")
        (is (not (str/blank? (get-in s [:check :name])))
            "token verification needs its owned label")
        "arg-named"
        (is (some? (get-in s [:check :arg]))
            (str "lesson " (:id l) " / “" (:title s) "”: arg-named needs :arg"))
        "review-comment"
        (is (and (not (str/blank? (get-in s [:check :name])))
                 (not (str/blank? (get-in s [:check :text]))))
            (str "lesson " (:id l) " / “" (:title s) "”: review-comment needs :name + :text"))
        nil))))


(deftest one-ring-per-action-and-every-typed-name-is-a-chip
  ;; From a reader walking lesson 18: a step that passed
  ;; through the Explorer filter, the row AND the row's ⋯ menu left the ring
  ;; on the filter — the spotlight has one place to be. The header of
  ;; fns.edn spells the conventions out; this pins them so the next compound
  ;; step or unpinned ⋯ fails here, not in front of a reader.
  (doseq [l (lessons), s (:steps l)
          :let [where (str "lesson " (:id l) " / “" (:title s) "”: ")
                target (:target s)
                body (:body s)]]
    (when (and (= "selected" (get-in s [:check :kind])) target)
      (let [stages (or (:targets s) [target])]
        (is (contains? #{"#search-input" "input[placeholder=\"Filter...\"]"} (last stages))
            (str where "Explorer selection must lead to the search field"))
        (when (next stages)
          (is (and (= ["#gd-brand-home"] (butlast stages))
                   (str/includes? body "[[Back to the editor]]"))
              (str where "explain how to return to the editor before the search")))))
    (testing "a filter-anchored step does not also open the ⋯ menu"
      (is (not (and (string? target)
                    (str/includes? target "placeholder=\"Filter...\"")
                    (str/includes? body "[[⋯]]")))
          (str where "split it — “Find X” (selected check) then “Extend it” (the ⋯ of X's row)")))
    (testing "a ⋯ target names its card — a bare one rings the first ⋯ painted"
      (is (not= target "button.more-actions-trigger")
          (str where "pin it: .node-overlay[data-fn-name=\"X\"] .ancestor-line[data-level=\"0\"] button.more-actions-trigger")))
    (testing "a picker step names what to TYPE as a copy chip, not only the [[row]]"
      ;; "pick [[str-upper]]" alone leaves the reader typing the name by hand;
      ;; "type `add` in the picker and pick [[core.arithmetic.add]]" is fine.
      (is (not (and (or (str/includes? body "picker")
                        (some #(str/includes? % "fn-picker") (:targets s)))
                    (re-find #"\bpick \[\[" body)
                    (not (re-find #"`[^`]+`" body))))
          (str where "say: type `x` in the picker's filter and click the [[x]] row")))
    (testing "a :targets chain starts at :target"
      (when-let [chain (:targets s)]
        (is (= (first chain) target)
            (str where "stage 1 of :targets must equal :target"))))))


(deftest created-rows-are-of-a-type-cleanup-handles
  ;; The end-of-tour offer lists what still exists and deletes it. A type the
  ;; deleter knows and the reporter does not is a row the reader is never told
  ;; about — and, if it is a lesson's only creation, never offered to delete.
  (doseq [l (lessons), s (:steps l)
          :let [c (:creates s)]
          :when c]
    (is (contains? creates-types (:type c))
        (str "lesson " (:id l) " / “" (:title s) "”: :creates type " (pr-str (:type c))
             " is outside " (pr-str creates-types)))
    (is (not (str/blank? (:name c)))
        (str "lesson " (:id l) " / “" (:title s) "”: :creates needs a :name"))))


(deftest requires-names-a-signal-or-a-capability
  (doseq [l (lessons)
          :let [need (:requires l)]
          :when need]
    (is (or (contains? require-signals need) (contains? known-capabilities need))
        (str "lesson " (:id l) ": :requires " (pr-str need)
             " is neither a named signal " (pr-str require-signals)
             " nor a known capability " (pr-str known-capabilities)
             " — the picker would render it as “needs " need "” and gate it on"
             " a capability nobody grants"))))


(deftest chapters-are-contiguous-in-reading-order
  ;; The picker emits a heading whenever the chapter CHANGES, so a lesson
  ;; filed under an earlier chapter but placed later prints that heading a
  ;; second time. That shipped once (lesson 24 sat after “Your organization”
  ;; carrying “The editor”).
  (let [order (map :chapter (lessons))
        runs (map first (partition-by identity order))]
    (is (= (count runs) (count (distinct runs)))
        (str "each chapter appears as ONE contiguous run; got " (pr-str runs)))))


(defn- selector-tokens
  "Class / id tokens named by a lesson's DOM selectors and spotlight
   targets — `.gd-asset-row`, `#gd-pkg-chip`, `[data-section=…]` is
   skipped (attribute selectors are checked by their own literal)."
  [l]
  (let [strings (concat (keep :target (:steps l))
                        (keep #(get-in % [:check :selector]) (:steps l)))]
    (mapcat #(map second (re-seq #"[.#]([a-zA-Z][\w-]+)" %)) strings)))


(deftest every-selector-a-lesson-points-at-still-exists
  ;; The six organization lessons are never walked by a browser guard (they
  ;; need a tenancy addon the e2e stack doesn't have), so a renamed class in
  ;; the members / grants / apps panels would rot there unnoticed. Grep the
  ;; shipped sources instead: cheap, and it covers every lesson equally.
  (let [sources (->> (concat (file-seq (io/file "resources/packages/app"))
                             (file-seq (io/file "resources/packages/registry")))
                     (filter java.io.File/.isFile)
                     (filter #(re-find #"\.(js|edn|css)$" (java.io.File/.getName %)))
                     (map slurp)
                     (str/join "\n"))]
    (doseq [l (lessons)
            token (distinct (selector-tokens l))]
      (is (str/includes? sources token)
          (str "lesson " (:id l) " points at “" token
               "”, which no longer appears in app/ or registry/ sources")))))


(def ^:private copy-keys
  "Every key `_tourCopy` asks the payload for. The client keeps an
   English fallback for each, so a missing key degrades rather than
   breaks — which is exactly why nothing else would notice that the
   graph copy stopped being the source of truth."
  #{:cleanup-title :cleanup-body :cleanup-confirm :cleanup-keep
    :cleanup-done :cleanup-failed
    :branch-title :branch-body :branch-confirm :branch-keep
    :branch-done :branch-failed
    :next-label :next-start :next-unfinished
    :next-note-branch :next-note-items
    :finished-title :finished-body :finished-close
    :paused
    :read-label :read-adds :read-only})


(deftest end-of-tour-copy-lives-in-the-graph
  ;; Step prose is data; the two end-of-tour prompts used to be string
  ;; literals in the client. They say what will be DELETED — the one place a
  ;; deployment is most likely to want different words — so they moved into
  ;; the same payload. The fallbacks in `_tourCopy` mean a drop-out is silent.
  (let [copy (:copy (payload))]
    (is (map? copy) "`:_tour-lessons` carries a `:copy` map")
    (doseq [k copy-keys]
      (is (not (str/blank? (get copy k)))
          (str "copy key " k " is missing — the client would fall back to its"
               " built-in English and the graph would stop being the source")))
    (is (empty? (set/difference (set (keys copy)) copy-keys))
        (str "copy carries a key no client reads: "
             (pr-str (set/difference (set (keys copy)) copy-keys))))))


(deftest copy-placeholders-are-ones-the-client-fills
  ;; `{branch}` / `{items}` / `{lesson}` / `{adds}` are substituted by `_tourCopy`'s
  ;; caller; any other `{…}` reaches the reader verbatim.
  (let [allowed #{"branch" "items" "lesson" "adds"}]
    (doseq [[k text] (:copy (payload))
            ph (map second (re-seq #"\{([a-z-]+)\}" (str text)))]
      (is (contains? allowed ph)
          (str "copy key " k " uses placeholder {" ph "}, which no caller"
               " fills — it would print literally")))))


;; ============================================================================
;; The tour and the WRITTEN lessons are two halves of one thing
;; ============================================================================

(defn- written-lesson-ids
  "Lesson ids with a file in `docs/tutorial/` (`NN-slug.md`)."
  []
  (into #{}
        (keep #(second (re-matches #"(\d{2}[a-z]?)-.*\.md" (java.io.File/.getName %))))
        (file-seq (io/file "docs/tutorial"))))


(defn- index-rows
  "`{id → status-cell}` from the index table in docs/tutorial/README.md."
  []
  (into {}
        (map (fn [[_ id status]] [id status]))
        (re-seq #"(?m)^\|\s*(\d{2}[a-z]?)\s*\|[^|]*\|\s*([^|]*?)\s*\|"
                (slurp (io/file "docs/tutorial/README.md")))))


(deftest every-tour-has-a-written-lesson
  ;; The tour is the SHOWN half; the file is the read half, and each lesson's
  ;; own last step points at the other one ("the written lesson NN covers…").
  ;; A tour with no file leaves that pointer dangling, and a reader who
  ;; prefers text with nothing to read.
  (let [written (written-lesson-ids)]
    (doseq [l (lessons)]
      (is (contains? written (:id l))
          (str "tour lesson " (:id l) " (\"" (:title l) "\") has no"
               " docs/tutorial/" (:id l) "-*.md")))))


(deftest the-index-marks-exactly-the-lessons-that-have-a-tour
  ;; The ▶ column is how a reader decides whether to open the editor. It is
  ;; hand-maintained, so it drifts silently in both directions: a new tour
  ;; nobody advertises, or a ▶ pointing at a lesson whose tour was removed.
  ;; The catalogue lists the text-only lessons too, so the reader sees the
  ;; whole tutorial from the editor — those rows must be exactly the index's
  ;; non-interactive ones, or the two halves disagree about what exists.
  (let [toured (into #{} (map :id) (lessons))
        rows (index-rows)
        text-rows (into #{} (map :id) (text-only))
        index-text (into #{} (keep (fn [[id status]]
                                     (when-not (str/includes? status "interactive") id)))
                         rows)]
    (is (seq rows) "the index table parsed")
    (is (= index-text text-rows)
        (str "the catalogue's text-only rows " (pr-str (sort text-rows))
             " must be the index's non-interactive lessons " (pr-str (sort index-text))))
    (doseq [[id status] rows]
      (if (contains? toured id)
        (is (str/includes? status "interactive")
            (str "lesson " id " HAS a tour but the index does not say"
                 " ▶ interactive (status: " (pr-str status) ")"))
        (is (not (str/includes? status "interactive"))
            (str "lesson " id " has NO tour but the index advertises one"
                 " (status: " (pr-str status) ")"))))
    (doseq [id toured]
      (is (contains? rows id)
          (str "tour lesson " id " is missing from the index table entirely")))))


(deftest a-lesson-that-needs-a-capability-says-so-in-both-places
  ;; `:requires` gates the tour; the written lesson has to warn too, or a
  ;; reader on the wrong plan follows a walkthrough of a panel they cannot
  ;; open. Cheap check: the file mentions the requirement.
  (doseq [l (lessons)
          :let [need (:requires l)]
          :when need]
    (let [f (first (filter #(re-matches (re-pattern (str (:id l) "-.*\\.md"))
                                        (java.io.File/.getName %))
                           (file-seq (io/file "docs/tutorial"))))
          text (some-> f slurp)]
      (is text (str "lesson " (:id l) " has a written file"))
      (when text
        (is (or (str/includes? text need)
                (str/includes? text "organization")
                (str/includes? text "tenancy")
                (str/includes? text "self-host"))
            (str "lesson " (:id l) " requires " (pr-str need)
                 " but its written lesson never says what it needs"))))))


(deftest branch-lessons-create-owned-context-before-user-functions
  (doseq [lesson (filter #(contains? #{"23" "24"} (:id %)) (lessons))]
    (is (:in-place lesson))
    (is (= "main" (:cleanup-branch lesson))
        "Cancellation must return to the stable root before removing sibling dependencies")
    (let [creations (keep :creates (:steps lesson))
          first-creation (first creations)]
      (is (= "branch" (:type first-creation))
          "The tutorial function must be born on its owned base, never main")
      (is (some #(= "fn" (:type %)) creations)))
    (doseq [step (:steps lesson)
            :when (= "branch" (get-in step [:creates :type]))]
      (is (= {:kind "created-branch" :name (get-in step [:creates :name])}
             (:check step))
          "An existing same-named branch cannot establish cleanup ownership"))))
