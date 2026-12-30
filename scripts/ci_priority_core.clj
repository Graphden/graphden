(ns ci-priority-core
  "Conservative early-test hints. These only change order; the registered CI and
   browser suites still run in full. Unknown paths deliberately yield no hint."
  (:require
    [babashka.fs :as fs]
    [ci-select]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.set :as set]
    [clojure.string :as str]
    [edamame.core :as reader]))


(declare dependency-distances namespace-entry)


(defn- browser-local-graph
  [sources browser-paths]
  (let [sources (into {} (map (fn [path] [(str (fs/file-name path)) (get sources path)])) browser-paths)]
    (reduce-kv
      (fn [graph file source]
        (reduce (fn [g [_ dependency]]
                  (let [dependency (if (str/ends-with? dependency ".js")
                                     dependency (str dependency ".js"))]
                    (if (contains? sources dependency)
                      (update g dependency (fnil conj #{}) file)
                      g)))
                graph
                (re-seq #"require\(['\"]\./([^'\"]+)['\"]\)" source)))
      {} sources)))


(defn- browser-local-consumers
  [browser-files local-graph owners]
  (let [distances (dependency-distances local-graph owners)]
    (->> browser-files
         (filter #(contains? distances %))
         (sort-by (juxt distances identity)))))


(def ^:private manual-kinds #{:runtime :unit :integration :browser})


(defn manual-hints
  "Comma-separated kind:name entries from the queue. Invalid hints fail before
   the gate starts; a typo must never silently lose the requested first test."
  [encoded]
  (reduce (fn [acc entry]
            (let [[kind name] (str/split entry #":" 2)
                  kind (keyword kind)]
              (when-not (and (contains? manual-kinds kind)
                             (re-matches #"[A-Za-z0-9_.-]+" (or name "")))
                (throw (ex-info "Invalid manual test priority" {:entry entry})))
              (update acc kind (fn [names]
                                 (if (some #{name} names) names (conj (or names []) name))))))
          {}
          (remove str/blank? (str/split (or encoded "") #","))))


(defn- manual-prefix
  [all names kind]
  (let [available (set all)
        missing (remove available names)]
    (when (seq missing)
      (throw (ex-info "Unknown manual test priority" {:kind kind :missing (vec missing)})))
    (vec names)))


(defn- priority-order
  [all manual automatic kind]
  (let [prefix (manual-prefix all manual kind)
        seen (set prefix)]
    (vec (distinct (concat prefix (remove seen automatic) all)))))


(defn- script-definitions
  "Top-level browser globals. Only uniquely owned names form graph edges."
  [source]
  (->> (concat (map second (re-seq #"(?m)^(?:async )?(?:function|class|const|let|var)\s+([A-Za-z_$][\w$]*)\b"
                                   source))
               (map second (re-seq #"\b(?:window|globalThis)\.([A-Za-z_$][\w$]*)\s*="
                                   source)))
       (filter #(>= (count %) 7))
       set))


(defn- browser-selectors
  [source]
  (set (re-seq #"\b(?:gd|fn|node|execute|tour)-[a-z][a-z0-9-]{5,}\b" source)))


(defn- browser-source-graph
  ([]
   (let [scripts (mapv str (fs/glob "resources/packages" "**/*.js"))
         browser (mapv str (fs/glob "tools/browser-test" "*.js"))
         sources (into {} (map (fn [path] [path (slurp path)]) (concat scripts browser)))]
     (browser-source-graph sources scripts browser)))
  ([sources scripts browser]
   (let [owners (reduce (fn [acc path]
                          (reduce (fn [a identifier] (update a identifier (fnil conj #{}) path))
                                  acc (script-definitions (get sources path))))
                        {} scripts)
         unique-owners (into {} (keep (fn [[identifier paths]]
                                        (when (= 1 (count paths)) [identifier (first paths)])))
                             owners)
         selector-consumers (reduce (fn [acc path]
                                      (reduce (fn [a css-selector] (update a css-selector (fnil conj #{}) path))
                                              acc (browser-selectors (get sources path))))
                                    {} browser)
         reverse-graph (reduce-kv
                         (fn [graph path source]
                           (reduce (fn [g identifier]
                                     (if-let [owner (get unique-owners identifier)]
                                       (if (= owner path) g (update g owner (fnil conj #{}) path))
                                       g))
                                   graph
                                   (distinct (re-seq #"\b[A-Za-z_$][\w$]{6,}\b" source))))
                         {} sources)
         reverse-graph (reduce
                         (fn [graph path]
                           (reduce (fn [g css-selector]
                                     (let [consumers (get selector-consumers css-selector)]
                                       (if (<= (count consumers) 15)
                                         (update g path (fnil into #{}) consumers)
                                         g)))
                                   graph (browser-selectors (get sources path))))
                         reverse-graph scripts)]
     {:sources sources :reverse reverse-graph
      :local (browser-local-graph sources browser)})))


(def ^:private cached-browser-source-graph
  ;; The CLI computes one immutable candidate plan per process. Tests may ask
  ;; for several changed paths in that same process.
  (memoize browser-source-graph))


(defn- component-roles
  "Read the shipped namespace→role contract without loading the JVM app."
  []
  (try
    (reduce (fn [roles {:keys [component entries]}]
              (let [view (some (fn [[role target]] (when (= role :view) target)) entries)]
                (update roles (namespace view) (fnil conj #{}) (name component))))
            {} (edn/read-string (slurp "resources/graphden/editor-components.edn")))
    (catch Exception e
      (println (str "⚠ component roles unavailable: " (ex-message e)
                    " — using conservative browser hints"))
      {})))


(def ^:private cached-component-roles (memoize component-roles))


(defn- component-source-seeds
  "A component graph reaches JS and tests that name its shipped role in a
   runtime access. Plain word matches are too broad for names such as keymap."
  [sources roles]
  (let [accesses (for [role roles
                       :let [camel (str/replace role #"-([a-z])"
                                                (fn [[_ letter]] (str/upper-case letter)))]]
                   (re-pattern (str "(?:\\.plans\\." (java.util.regex.Pattern/quote camel)
                                    "\\b|(?:componentNow|componentIdentity|gdUIComponentRuntimeIdentity|gdLoadUIComponentRuntime|gdUIComponentFailed)\\(\\s*['\"]"
                                    (java.util.regex.Pattern/quote role) "['\"])")))]
    (set (keep (fn [[path source]]
                 (when (and (or (str/starts-with? path "resources/packages/")
                                (str/starts-with? path "tools/browser-test/"))
                            (some #(re-find % source) accesses))
                   path)) sources))))


(defn- package-component-roles
  [path]
  (when (and (re-matches #"resources/packages/[^/]+/[^/]+/fns\.edn" path)
             (fs/exists? path))
    (try (get (cached-component-roles)
              (:namespace (edn/read-string (slurp path))))
         (catch Exception _ nil))))


(defn- precise-component-consumers
  "Explicit component runtime reads and their local helper importers precede
   broad shared-global and selector matches. Smaller helper fanout goes first."
  [browser-files {:keys [sources local]} path]
  (when-let [roles (seq (package-component-roles path))]
    (let [seeds (component-source-seeds sources roles)
          tests (set browser-files)
          browser-seeds (->> seeds
                             (filter #(str/starts-with? % "tools/browser-test/"))
                             (map (comp str fs/file-name)))
          direct (sort (filter tests browser-seeds))
          helper-groups (for [helper (remove tests browser-seeds)
                              :let [consumers (browser-local-consumers browser-files local #{helper})]
                              :when (seq consumers)]
                          [helper consumers])]
      (concat direct
              (mapcat second (sort-by (fn [[helper consumers]] [(count consumers) helper])
                                      helper-groups))))))


(defn- browser-source-consumers
  [browser-files {:keys [sources local] reverse-graph :reverse} path]
  (let [package-module (second (re-matches #"resources/packages/[^/]+/([^/]+)/fns\.edn" path))
        roles (when package-module (package-component-roles path))
        exact-seeds (when (seq roles) (component-source-seeds sources roles))
        module-tokens (when package-module
                        (set [package-module (str/replace package-module #"^ui-" "")]))
        seeds (cond
                (contains? sources path) #{path}
                (seq exact-seeds) exact-seeds
                (and package-module (str/includes? package-module "-"))
                (into #{} (keep (fn [[script source]]
                                  (when (and (str/starts-with? script "resources/packages/")
                                             (some #(str/includes? source %) module-tokens))
                                    script))) sources)
                :else #{})
        distances (dependency-distances reverse-graph seeds)
        reached (->> distances
                     (filter (fn [[candidate depth]]
                               (and (<= depth 3)
                                    (str/starts-with? candidate "tools/browser-test/"))))
                     (sort-by (juxt second first))
                     (map first))
        tests (set browser-files)
        direct (keep (fn [candidate]
                       (let [name (str (fs/file-name candidate))]
                         (when (contains? tests name) name))) reached)
        helpers (into #{} (map (comp str fs/file-name))
                      (remove #(contains? tests (str (fs/file-name %))) reached))]
    (concat direct (browser-local-consumers browser-files local helpers))))


(def ^:private cached-api-source-graph
  ;; Parse namespace forms without loading the application or its packages.
  (memoize
    (fn []
      (reduce
        (fn [graph path]
          (let [path (str path)
                {:keys [name deps]} (namespace-entry path)]
            (-> graph
                (assoc-in [:by-path path] name)
                (cond-> (str/starts-with? path "resources/packages/")
                  (assoc-in [:packages name] path))
                (update :reverse
                        (fn [consumers]
                          (reduce #(update %1 %2 (fnil conj #{}) name)
                                  consumers deps))))))
        {:by-path {} :packages {} :reverse {}}
        (concat (fs/glob "src" "**/*.clj")
                (fs/glob "resources/packages" "**/impls.clj"))))))


(defn- source-api-modules
  [path]
  (when (str/starts-with? path "src/")
    (try
      (let [{:keys [by-path packages] consumers :reverse} (cached-api-source-graph)
            source (get by-path path)
            distances (dependency-distances consumers (if source #{source} #{}))]
        (->> packages
             (keep (fn [[name module]]
                     (when-let [depth (get distances name)] [depth module])))
             (sort-by (juxt first second))
             (map second)))
      (catch Exception e
        (println (str "⚠ API namespace graph unavailable: " (ex-message e)
                      " — running the full browser suite without API hints"))
        []))))


(defn- module-functions
  [{:keys [fns private-fns]}]
  (concat fns private-fns))


(defn- resolved-binding
  "Follow projections through bindings in this definition only. A free input
   or a cycle gives no static evidence. One-element paths allow either spelling."
  [bindings path]
  (loop [path path seen #{}]
    (when-not (contains? seen path)
      (let [expr (or (get bindings path)
                     (when (= 1 (count path)) (get bindings (first path))))]
        (when (vector? expr)
          (if (= :project (first expr))
            (when (vector? (second expr))
              (recur (second expr) (conj seen path)))
            expr))))))


(defn- module-reference
  [module-ns target]
  (if (qualified-keyword? target) target (keyword module-ns (name target))))


(defn- module-routes
  "Read the literal path and the handler reference at its declared position
   in a route graph. Do not descend into literal data or assume a wrapper."
  [module]
  (for [{:keys [bind]} (module-functions module)
        :let [[op path] (resolved-binding bind [:path])]
        :when (and (= :value op) (string? path) (str/starts-with? path "/"))
        k (keys bind)
        :let [address (if (vector? k) k [k])]
        :when (= :handler (peek address))
        :let [[kind target] (resolved-binding bind address)]
        :when (and (= :ref kind) (keyword? target))]
    [(module-reference (:namespace module) target) (str "/api" path)]))


(defn- route-handler-paths
  "Index routes by qualified handler so another module's local name cannot match."
  []
  (reduce (fn [paths file]
            (reduce (fn [index [handler path]]
                      (update index handler (fnil conj #{}) path))
                    paths (module-routes (edn/read-string (slurp (str file))))))
          {} (fs/glob "resources/packages" "**/fns.edn")))


(def ^:private cached-route-handler-paths
  (memoize (fn [_root] (route-handler-paths))))


(defn- package-api-paths
  "Read literal routes and routes whose handler is defined by this package."
  [definitions handler-links?]
  (let [module (edn/read-string (slurp definitions))
        direct (set (map second (module-routes module)))]
    (if handler-links?
      (let [by-handler (cached-route-handler-paths (str (fs/cwd)))]
        (into direct (mapcat #(get by-handler (module-reference (:namespace module) (:name %))))
              (module-functions module)))
      direct)))


(defn- literal-api-consumer?
  [paths source]
  (let [literals (map second (re-seq #"['\"`](/api/[^'\"`\s]*)" source))]
    (some (fn [path]
            (let [segments (map (fn [segment]
                                  (if (str/starts-with? segment ":")
                                    "[^/?#]+"
                                    (java.util.regex.Pattern/quote segment)))
                                (str/split path #"/" -1))
                  pattern (re-pattern (str (str/join "/" segments) "(?:[?#].*)?"))]
              (some #(re-matches pattern %) literals)))
          paths)))


(defn- api-consumer?
  [paths source generated?]
  (or (literal-api-consumer? paths source)
      (and generated?
           (some (fn [path]
                   (when-not (str/includes? path ":")
                     (str/includes? source
                                    (str "api_" (str/replace (subs path 5) #"[^A-Za-z0-9]+" "_")))))
                 paths))))


(defn- editor-api-selector-consumers
  "A browser test or local helper that uses two of the editor API consumer's
   data attributes observes the returned DOM contract. One shared attribute
   alone is too common to establish a useful early-test link."
  [browser-files {:keys [sources local]} script]
  (let [contracts (set (re-seq #"data-[a-z][a-z0-9-]{4,}" (get sources script "")))
        matches (->> sources
                     (keep (fn [[file source]]
                             (when (and (str/starts-with? file "tools/browser-test/")
                                        (<= 2 (count (set/intersection
                                                       contracts
                                                       (set (re-seq #"data-[a-z][a-z0-9-]{4,}" source))))))
                               (str (fs/file-name file)))))
                     sort)
        tests (set browser-files)]
    (concat (filter tests matches)
            (mapcat (fn [helper]
                      (let [consumers (browser-local-consumers browser-files local #{helper})]
                        (when (<= (count consumers) 15) consumers)))
                    (remove tests matches)))))


(defn- browser-api-module-consumers
  "Find browser files connected to one package's declared HTTP paths."
  [browser-files {:keys [sources local] :as graph} definitions package-source?]
  (when (fs/exists? definitions)
    (let [paths (package-api-paths definitions package-source?)
          consumers (->> sources
                         (keep (fn [[file source]]
                                 (when (api-consumer? paths source package-source?) file)))
                         sort)
          tests (set browser-files)
          direct (filter #(contains? tests (str (fs/file-name %))) consumers)
          ;; Common cleanup helpers mention many APIs; their whole
          ;; importer fanout is weaker evidence than a direct call.
          helper-groups (for [helper consumers
                              :when (str/starts-with? helper "tools/browser-test/")
                              :when (not (contains? tests (str (fs/file-name helper))))
                              :let [files (browser-local-consumers browser-files local
                                                                   #{(str (fs/file-name helper))})]
                              :when (<= (count files) 15)]
                          [helper files])
          editor-groups (for [script consumers
                              :when (and package-source? (str/starts-with? script "resources/packages/"))
                              :let [files (editor-api-selector-consumers browser-files graph script)]
                              :when (seq files)]
                          [script files])]
      (vec (concat (map (comp str fs/file-name) direct)
                   (mapcat second (sort-by (fn [[helper files]] [(count files) helper]) helper-groups))
                   (mapcat second (sort-by (fn [[script files]] [(count files) script]) editor-groups)))))))


(defn- browser-api-consumers
  [module-consumers path]
  (let [modules (if (re-matches #"resources/packages/[^/]+/[^/]+/(?:fns\.edn|impls\.clj)" path)
                  [path]
                  (source-api-modules path))
        package-source? (str/starts-with? path "resources/packages/")]
    (mapcat (fn [module-path]
              (let [definitions (str/replace module-path #"(?:fns\.edn|impls\.clj)$" "fns.edn")]
                (module-consumers definitions package-source?)))
            modules)))


(defn changed-paths
  "Use the same path set as CI scoping. A missing base yields no early hints;
   the full gate widens as usual."
  [base]
  (when (and (string? base) (not (str/blank? base)))
    (ci-select/changed-files base)))


(defn browser-first
  "Existing browser files directly changed, reachable through JS globals,
   selectors and local helper imports, or sharing a filename stem. This only
   moves tests earlier; the shell runner validates the complete suite."
  [changed]
  (when changed
    (let [browser-files (->> (fs/glob "tools/browser-test" "edit-*.test.js")
                             (map (comp str fs/file-name))
                             sort
                             vec)
          {:keys [local] :as graph} (cached-browser-source-graph)
          api-module-consumers (memoize (partial browser-api-module-consumers browser-files graph))
          editor-js? #(and (str/starts-with? % "resources/packages/app/editor/")
                           (str/ends-with? % ".js"))
          changed-editor-js (sort (filter editor-js? changed))
          changed-other (sort (remove editor-js? changed))
          changed-helper-groups (for [path changed-other
                                      :when (re-matches #"tools/browser-test/[^/]+\.js" path)
                                      :when (not (re-matches #"tools/browser-test/edit-[^/]+\.test\.js" path))
                                      :let [files (browser-local-consumers browser-files local
                                                                           #{(str (fs/file-name path))})]
                                      :when (seq files)]
                                  [path files])
          source-consumers (fn [path]
                             (cond
                               (re-matches #"tools/browser-test/edit-[^/]+\.test\.js" path)
                               []

                               (re-matches #"tools/browser-test/[^/]+\.js" path)
                               (browser-local-consumers browser-files local
                                                        #{(str (fs/file-name path))})

                               (str/starts-with? path "resources/packages/app/editor/")
                               (let [basename (str (fs/file-name path))
                                     stem (-> basename
                                              (str/replace #"^editor-" "")
                                              (str/replace #"\.(js|css)$" "")
                                              (str/replace #"-graph$" ""))
                                     prefix (str "edit-" stem "-")]
                                 (concat (filter #(or (= % (str "edit-" stem ".test.js"))
                                                      (str/starts-with? % prefix))
                                                 browser-files)
                                         (browser-source-consumers browser-files graph path)))

                               :else (browser-source-consumers browser-files graph path)))]
      (->> (concat
             (->> changed
                  sort
                  (filter #(re-matches #"tools/browser-test/edit-[^/]+\.test\.js" %))
                  (map (comp str fs/file-name)))
             (mapcat second (sort-by (fn [[path files]] [(count files) path])
                                     changed-helper-groups))
             (mapcat #(precise-component-consumers browser-files graph %)
                     (sort changed))
             ;; Direct editor modules are stronger evidence than generic API
             ;; roots or shared package graphs, which often reach every file.
             (mapcat source-consumers changed-editor-js)
             (mapcat #(browser-api-consumers api-module-consumers %) (sort changed))
             (mapcat source-consumers changed-other))
           distinct
           (filter #(fs/exists? (str "tools/browser-test/" %)))
           vec))))


(defn browser-order
  "Priority is a permutation of the existing browser suite, never a filter."
  ([changed] (browser-order changed []))
  ([changed manual]
   (let [all (->> (fs/glob "tools/browser-test" "edit-*.test.js")
                  (map (comp str fs/file-name))
                  sort
                  vec)]
     (priority-order all manual (browser-first changed) :browser))))


(defn runtime-first
  "Find runtime tests that explicitly mention a changed editor source file.
   A textual match can add an early test but can never exclude one."
  [changed]
  (when changed
    (let [editor-names (->> changed
                            (filter #(re-matches #"resources/packages/app/editor/[^/]+\.(?:js|css)" %))
                            (map #(str (fs/file-name %)))
                            set)
          test-files (sort (fs/glob "tools/runtime-test" "*.test.js"))]
      (->> test-files
           (filter (fn [path]
                     (or (contains? changed (str path))
                         (some #(str/includes? (slurp (str path)) %) editor-names))))
           (map str)
           vec))))


(defn runtime-order
  "Move directly related JS files first while retaining the full file roster."
  ([changed] (runtime-order changed []))
  ([changed manual]
   (let [all (mapv str (sort (fs/glob "tools/runtime-test" "*.test.js")))
         paths (mapv #(str "tools/runtime-test/" %) manual)]
     (priority-order all paths (runtime-first changed) :runtime))))


(def ^:private non-unit-tags [:integration :container-e2e :perf])


(defn- unit-eligible?
  [value]
  (not-any? #(contains? (meta value) %) non-unit-tags))


(defn- unit-test-form?
  [form]
  (and (seq? form)
       (= 'deftest (first form))
       (symbol? (second form))
       (unit-eligible? form)
       (unit-eligible? (second form))))


(defn- integration-test-form?
  [form ns-integration?]
  (and (seq? form)
       (= 'deftest (first form))
       (symbol? (second form))
       (or ns-integration?
           (some #(contains? (meta %) :integration) [form (second form)]))))


(defn- focused-namespace
  [path kind]
  (try
    (with-open [input (io/reader path)]
      (let [stream (reader/reader input)
            ;; Reading an ns form does not install its aliases. This selector
            ;; only needs test metadata, so preserve alias names without loading code.
            opts (reader/normalize-opts
                   {:read-cond :allow :features #{:clj :bb}
                    :fn true :regex true :var true :deref true :syntax-quote true
                    :auto-resolve #(or % "ci-priority-core")})
            form (reader/parse-next stream opts)
            name (when (and (seq? form) (= 'ns (first form))) (second form))
            ns-integration? (boolean (and name (contains? (meta name) :integration)))
            selected? (case kind
                        :unit (and (unit-eligible? name) unit-test-form?)
                        :integration #(integration-test-form? % ns-integration?))]
        (when (and (symbol? name) selected?)
          (loop [form (reader/parse-next stream opts)]
            (cond
              (= ::reader/eof form) nil
              (selected? form) (str name)
              :else (recur (reader/parse-next stream opts)))))))
    (catch Exception _ nil)))


(defn- libspec-names
  [spec]
  (cond
    (symbol? spec) [spec]
    (and (vector? spec) (symbol? (first spec)))
    (let [[prefix & more] spec]
      (if (vector? (first more))
        (mapcat (fn [child]
                  (when (and (vector? child) (symbol? (first child)))
                    [(symbol (str prefix "." (first child)))]))
                more)
        [prefix]))
    :else []))


(defn- literal-links
  "Conservative source hints for common literal dynamic links. The full
   roster still runs, so an unrecognized expression cannot exclude a test."
  [source]
  {:deps (->> (re-seq #"\(\s*(?:clojure\.core/)?(?:requiring-resolve|resolve|require)\s+'([^\s\)\]\}]+)"
                      source)
              (map second)
              (map (fn [value]
                     (let [sym (symbol value)]
                       (if-let [ns-name (namespace sym)]
                         (symbol ns-name) sym))))
              set)
   :packages (->> (re-seq #"\bimpls-fixture\s+\"([^\"]+)\"\s+\"([^\"]+)\""
                          source)
                  (map (fn [[_ package module]] [package module]))
                  set)
   :fn-packages (->> (re-seq #"\bload-module-fns\s+\"([^\"]+)\"\s+\"([^\"]+)\""
                             source)
                     (map (fn [[_ package module]] [package module]))
                     set)})


(defn- namespace-entry
  [path]
  (with-open [reader (java.io.PushbackReader. (io/reader path))]
    (binding [*read-eval* false]
      (let [form (read {:read-cond :allow :features #{:clj :bb}} reader)
            name (when (and (seq? form) (= 'ns (first form))) (second form))
            links (literal-links (slurp path))
            source-modules (or (:ci/package-source-modules (meta name)) #{})]
        (when-not (symbol? name)
          (throw (ex-info "Expected ns form" {:path path})))
        {:name name
         :package-impl-consumer? (boolean (:ci/package-impl-consumer (meta name)))
         :all-test-source-consumer? (boolean (:ci/all-test-source-consumer (meta name)))
         :all-core-source-consumer? (boolean (:ci/all-core-source-consumer (meta name)))
         :deps (into (->> (drop 2 form)
                          (filter #(and (seq? %) (#{:require :use :require-macros} (first %))))
                          (mapcat rest)
                          (mapcat libspec-names)
                          set)
                     (:deps links))
         :packages (into (:packages links) source-modules)
         :fn-packages (into (:fn-packages links) source-modules)}))))


(defn- clojure-files
  []
  (concat (fs/glob "src" "**/*.clj")
          (fs/glob "test" "**/*.clj")))


(defn- namespace-graph
  []
  (reduce (fn [graph path]
            (let [path (str path)
                  entry (namespace-entry path)]
              (when (contains? (:by-name graph) (:name entry))
                (throw (ex-info "Duplicate namespace" {:path path :name (:name entry)})))
              (-> graph
                  (assoc-in [:by-path path] entry)
                  (assoc-in [:by-name (:name entry)] path)
                  (cond-> (:package-impl-consumer? entry)
                    (update :package-impl-consumers (fnil conj #{}) (:name entry)))
                  (cond-> (:all-test-source-consumer? entry)
                    (update :all-test-source-consumers (fnil conj #{}) (:name entry)))
                  (cond-> (:all-core-source-consumer? entry)
                    (update :all-core-source-consumers (fnil conj #{}) (:name entry)))
                  (update :package-consumers
                          (fn [consumers]
                            (reduce (fn [r [package module]]
                                      (update r [package module] (fnil conj #{})
                                              (:name entry)))
                                    consumers (:packages entry))))
                  (update :package-fn-consumers
                          (fn [consumers]
                            (reduce (fn [r [package module]]
                                      (update r [package module] (fnil conj #{})
                                              (:name entry)))
                                    consumers (:fn-packages entry))))
                  (update :reverse
                          (fn [consumers]
                            (reduce (fn [r dep]
                                      (update r dep (fnil conj #{}) (:name entry)))
                                    consumers (:deps entry)))))))
          {:by-path {} :by-name {} :reverse {} :package-consumers {}
           :package-fn-consumers {}
           :package-impl-consumers #{}
           :all-test-source-consumers #{} :all-core-source-consumers #{}}
          (clojure-files)))


(defn- dependency-distances
  [reverse-graph sources]
  (loop [distances (zipmap sources (repeat 0))
         frontier (set sources)
         depth 1]
    (if (empty? frontier)
      distances
      (let [next-frontier (->> frontier
                               (mapcat #(get reverse-graph %))
                               (remove #(contains? distances %))
                               set)]
        (recur (into distances (map #(vector % depth)) next-frontier)
               next-frontier
               (inc depth))))))


(defn- test-layers
  "All reachable test namespaces, grouped by shortest require distance.
   The Kaocha runner completes each layer before starting the next. A parse
   failure removes hints altogether; the unchanged full suite still runs."
  [changed kind snapshot]
  (when (seq changed)
    (try
      (let [{:keys [by-path package-consumers package-fn-consumers package-impl-consumers
                    all-test-source-consumers all-core-source-consumers]
             consumers :reverse}
            @snapshot
            sources (->> changed
                         (filter #(or (str/starts-with? % "src/")
                                      (str/starts-with? % "test/")))
                         (filter #(str/ends-with? % ".clj"))
                         (keep #(get-in by-path [% :name]))
                         set)
            package-sources (->> changed
                                 (keep (fn [path]
                                         (when-let [[_ package module filename]
                                                    (re-matches
                                                      #"resources/packages/([^/]+)/([^/]+)/(impls\.clj|fns\.edn)"
                                                      path)]
                                           (get (if (= filename "fns.edn")
                                                  package-fn-consumers
                                                  package-consumers)
                                                [package module]))))
                                 (mapcat identity)
                                 set)
            package-impl-sources (when (some #(re-matches
                                                #"resources/packages/[^/]+/[^/]+/impls\.clj"
                                                %)
                                             changed)
                                   package-impl-consumers)
            implicit-edges (reduce
                             (fn [edges path]
                               (if-let [source (get-in by-path [path :name])]
                                 (cond
                                   (str/starts-with? path "test/")
                                   (update edges source (fnil into #{})
                                           all-test-source-consumers)

                                   (str/starts-with? path "src/")
                                   (update edges source (fnil into #{})
                                           all-core-source-consumers)

                                   :else edges)
                                 edges))
                             {} changed)
            distances (dependency-distances (merge-with into consumers implicit-edges)
                                            (into sources
                                                  (concat package-sources package-impl-sources)))
            test-entries (->> by-path
                              (filter (fn [[path _]]
                                        (and (str/starts-with? path "test/")
                                             (str/ends-with? path "_test.clj"))))
                              (keep (fn [[path {:keys [name]}]]
                                      (when-let [depth (get distances name)]
                                        (when (focused-namespace path kind)
                                          [depth (str name)]))))
                              (sort-by (juxt first second)))]
        (->> test-entries
             (partition-by first)
             (mapv (fn [layer]
                     {:depth (ffirst layer) :names (mapv second layer)}))))
      (catch Exception e
        (println (str "⚠ Clojure namespace graph unavailable: " (ex-message e)
                      " — running the full suite without early hints"))
        []))))


(defn unit-layers
  [changed]
  (when changed (mapv :names (test-layers changed :unit (delay (namespace-graph))))))


(defn integration-layers
  [changed]
  (when changed (mapv :names (test-layers changed :integration (delay (namespace-graph))))))


(defn unit-first
  "All reachable unit namespaces in dependency-distance order."
  [changed]
  (when changed (vec (mapcat identity (unit-layers changed)))))


(defn integration-first
  "All reachable integration namespaces in dependency-distance order."
  [changed]
  (when changed (vec (mapcat identity (integration-layers changed)))))


(defn plan
  "Run every affected candidate early, in dependency order. The changed graph
   determines the wave size; the suite runners execute its exact complement."
  ([changed] (plan changed {}))
  ([changed manual]
   (let [snapshot (delay (namespace-graph))
         eligible (fn [kind]
                    (into #{} (keep #(focused-namespace (str %) kind))
                          (fs/glob "test" "**/*_test.clj")))
         layers (fn [kind automatic]
                  (let [names (get manual kind [])
                        first-names (manual-prefix (when (seq names) (eligible kind)) names kind)
                        selected (set first-names)]
                    (into (if (and (= kind :unit) (seq first-names))
                            [first-names]
                            (mapv vector first-names))
                          (keep (fn [layer]
                                  (let [remaining (vec (remove selected layer))]
                                    (when (seq remaining) remaining)))
                                automatic))))
         unit-groups (layers :unit (mapv :names (test-layers changed :unit snapshot)))
         integration-groups (layers :integration (mapv :names (test-layers changed :integration snapshot)))]
     {:runtime (vec (distinct (concat (map #(str "tools/runtime-test/" %)
                                           (get manual :runtime []))
                                      (runtime-first changed))))
      :unit (vec (mapcat identity unit-groups))
      :unit-layers unit-groups
      :unit-manual (vec (get manual :unit []))
      :integration (vec (mapcat identity integration-groups))
      :integration-layers integration-groups
      :browser (vec (distinct (concat (get manual :browser [])
                                      (browser-first changed))))})))
