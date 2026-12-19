(ns structured-input-stock-replay
  "Offline comparison of authored declarations with an approved installation.
   Planning never writes to the checkout. Only a verified complete closure
   can be staged, and only in a fresh directory."
  (:require
    [babashka.fs :as fs]
    [clojure.java.io :as io]
    [graphden.editor.config-resolution :as resolution]
    [graphden.executor.registry.core :as registry]
    [graphden.executor.source-contract :as contract]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.read-view :as view]
    [graphden.input.stock-catalog :as stock]
    [graphden.packages.loader :as loader]
    [graphden.packages.rebase :as rebase]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-graph-codec :as codec]
    [graphden.packages.structured-layout :as layout]
    [graphden.packages.structured-module :as structured-module]
    [graphden.packages.structured-shared :as shared]
    [graphden.packages.structured-types :as structured-types]
    [graphden.packages.sync :as sync]
    [graphden.storage.protocol.core :as sp]
    [graphden.storage.remote.core :as remote]
    [graphden.util.ns-path :as ns-path]
    [graphden.versioning.storage.core :as versioned]
    [structured-input-cst :as cst]
    [structured-input-dry-run :as dry]
    [structured-input-inventory :as inventory])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.nio.file
      CopyOption
      Files
      Path)
    (java.util.zip
      GZIPInputStream)))


(defn- reject!
  [code]
  (throw (ex-info "Cannot compare package inputs with the original snapshot" {:code code})))


(defn- by-id
  [rows]
  (let [index (into {} (map (juxt :id identity)) rows)]
    (when-not (and (= (count index) (count rows)) (every? uuid? (keys index)))
      (reject! :invalid-row-identities))
    index))


(defn- original-index
  [rows]
  {:functions (by-id (:fn rows))
   :fields (by-id (:slot rows))
   :members (group-by :fn-id (:fn-slot rows))
   :bindings (group-by :fn-id (:binding rows))
   :items (group-by :binding-id (:binding-list-item rows))})


(defn- canonical-row
  [row]
  ;; SQL fills absent columns with nil. A nil inside a literal is data.
  (into {} (remove (comp nil? val)) (dissoc row :kind :org-id)))


(defn- declaration
  [{:keys [functions fields members bindings items]} paths id]
  (let [row (functions id)
        f (if (and paths (:namespace-id row))
            (update row :namespace-id #(or (paths %) (reject! :unknown-namespace)))
            row)
        slots (members id)
        edges (bindings id)
        ordered #(mapv canonical-row (sort-by :id %))]
    (when f
      {:function (canonical-row f)
       :members (ordered slots)
       :fields (ordered (map #(or (fields (:slot-id %)) (reject! :missing-slot)) slots))
       :bindings (ordered edges)
       :items (ordered (mapcat (comp items :id) edges))})))


(defn- with-inline-rows
  "The package parser lifts anonymous calls before parsing individual
   declarations. Follow references to those lifted owners, including list
   operands, without mistaking a named dependency for an inline call."
  [lifted {:keys [rows] :as group}]
  (loop [pending [rows] seen #{} result #{}]
    (if-let [batch (peek pending)]
      (let [refs (into #{} (comp (keep :ref-fn-id) (filter lifted) (remove seen)) batch)]
        (when (some #(empty? (lifted %)) refs) (reject! :missing-inline-owner))
        (recur (into (pop pending) (map lifted) refs) (into seen refs) (into result batch)))
      (assoc group :rows result :lifted-ids (vec (sort seen))))))


(defn- parent-revision
  "The verified service migration specializes the version query one
   level above its original parent. Keep other parent spellings intact."
  [installed id source body]
  (when (and (= id (ids/fn-id "app.execution" :_list-services-fn-rows))
             (= [(ids/fn-id "storage.versioned" :resolve-fn-rows)] (get-in installed [:functions id :parent-ids]))
             (#{:resolve-fn-rows :storage.versioned/resolve-fn-rows} (:parent source))
             (= :storage.versioned/resolve-versioned-rows (:parent body)))
    [(:parent source) (:parent body)]))


(defn- proposal
  [installed paths read-body {:keys [source rows lifted-ids]}]
  (let [qualified [(:namespace source) (:name source)]
        id (apply ids/fn-id qualified)
        entry {:id id :definition qualified :file (:source-file source)}]
    (try
      (let [authored (original-index (group-by :kind rows))
            owners (keys (:functions authored))]
        (if (and (contains? (:functions authored) id)
                 (every? #(migration/same-edn? (declaration authored nil %) (declaration installed paths %)) owners))
          (let [body (read-body id)
                revision (parent-revision installed id source body)]
            (cond-> (assoc entry :proposed body)
              revision (assoc :parent-revision revision)
              (seq lifted-ids) (assoc :generated (mapv (fn [child] {:id child :body (read-body child)}) lifted-ids))))
          (assoc entry :code :original-declaration-drift)))
      (catch clojure.lang.ExceptionInfo e
        (assoc entry :code (or (:code (ex-data e)) :unsupported-installed-body))))))


(defn- frozen-graph
  [catalog]
  (context/build-context {:fns (by-id (:fn catalog)) :fields (by-id (:slot catalog))
                          :members (view/input-members (:fn catalog) (group-by :fn-id (:fn-slot catalog)))
                          :bindings (by-id (:input-binding catalog))}))


(defn- private-helpers
  "Include every migration-created composition once in its owning module.
   Failure to reconstruct a helper blocks that module's complete preview."
  [read-body generated entries]
  (let [by-namespace (group-by (comp first key) generated)
        last-owners (into {} (map (juxt (comp first :definition) :id)) entries)]
    (mapv (fn [{:keys [id definition] :as entry}]
            (let [path (first definition)
                  helpers (by-namespace path)]
              (if (and (seq helpers) (= id (last-owners path)) (not (:code entry)))
                (try
                  (let [extra (mapv (fn [[_ child]] {:id child :body (read-body child)}) (sort-by val helpers))]
                    (-> entry
                        (assoc :private-origins (into {} helpers))
                        (update :generated (fnil into []) extra)))
                  (catch clojure.lang.ExceptionInfo error
                    (assoc entry :private-error (or (:code (ex-data error)) :unsupported-generated-owner))))
                entry))) entries)))


(defn- candidates
  [source frozen paths groups]
  (let [installed (original-index source)
        read-body (codec/checked-body-reader frozen paths)
        lifted (into {} (map (juxt #(get-in % [:source :fn-id]) :rows)) (remove :authored? groups))
        owners (filter (fn [{:keys [authored? source]}] (and authored? (or (:parent source) (:parents source)))) groups)
        results (mapv (comp (partial proposal installed paths read-body) (partial with-inline-rows lifted)) owners)]
    (when-not (= (count results) (count (set (map :id results)))) (reject! :duplicate-declaration))
    (private-helpers read-body (::codec/generated-owners frozen) results)))


(defn- preview
  [roots by-file load-module [repository path checksum]]
  (let [location {:repository repository :path path}
        entries (by-file [repository path])
        text (dry/checked-text (roots repository) path checksum)]
    (try
      (when-let [error (some :private-error entries)] (reject! error))
      (let [approved (into {} (mapcat :private-origins) entries)
            patch (cst/preview-installed-module text entries approved)
            target (:text (cst/apply-text patch text))
            generated (vec (distinct (mapcat :generated entries)))
            admission {:sha256 (:target-sha256 patch) :generated-ids (mapv :id generated)}
            loaded (load-module (String/.getBytes target StandardCharsets/UTF_8) admission)]
        (when-not (migration/same-edn? (into {} (map (juxt :id :body)) generated) (:generated loaded))
          (reject! :generated-body-drift))
        (when-not (= :already-applied (:status (cst/apply-text patch target)))
          (reject! :unstable-preview))
        (assoc location :status (if (= text target) :unchanged :preview) :patch patch
               :admission admission :generated generated))
      (catch clojure.lang.ExceptionInfo error
        (assoc location :status :blocked
               :reason (or (:reason (ex-data error)) (:code (ex-data error)) :unsupported-source))))))


(defn- previews
  [repositories pinned names declarations load-module]
  (let [roots (into {} (map (juxt :label :root)) repositories)
        files (for [{:keys [label source-identity packages]} (:repositories pinned)
                    package packages :when (names (:name package))
                    path (:listed package)]
                [label path (get-in source-identity [:file-checksums path])])
        by-path (group-by second files)
        address (fn [{:keys [file]}]
                  (let [[match & others] (by-path file)]
                    (when (or (nil? match) (seq others)) (reject! :ambiguous-source-path))
                    (subvec match 0 2)))
        results (mapv (partial preview roots (group-by address declarations) load-module) files)]
    (when-not (= pinned (inventory/inventory repositories)) (reject! :source-drift))
    results))


(defn- dependency-names
  [{:keys [fns]} paths]
  (let [qualified (into {}
                        (keep (fn [[id {:keys [namespace-id name]}]]
                                (when-let [path (paths namespace-id)]
                                  (when (and (seq name) (= id (ids/fn-id path (keyword name))))
                                    [(keyword path name) id])))) fns)
        groups (group-by #(keyword (name (key %))) qualified)]
    (into qualified (keep (fn [[label matches]]
                            (when (= 1 (count matches)) [label (val (first matches))]))) groups)))


(defn- declared-types
  "Collect external type names needed to resolve local declarations
   before linking. Skip literal, argument-name and predicate positions."
  [{:keys [configure input parent parents] :as definition}]
  (let [labels (volatile! #{})
        remember (fn [label]
                   (when-not (some #{label} ids/primitive-names) (vswap! labels conj label))
                   label)]
    (rebase/rewrite-references (select-keys definition [:type :list :map :union :tuple :refine :variant :fn-type]) remember)
    (doseq [{:keys [type]} (concat (vals configure) (vals (:alias-sources definition))) :when type]
      (rebase/rewrite-type-references type remember))
    (when-not (or parent parents)
      (doseq [spec (vals input)] (rebase/rewrite-type-references spec remember)))
    @labels))


(defn- fresh-environment
  [dependency-for names ns-name definitions]
  (let [owners (into #{} (map #(ids/fn-id ns-name (:name %))) definitions)
        private-ids (into owners (map #(:id (migration/input-type-record {:id %}))) owners)
        refs (into {} (remove (comp owners val)) names)
        local (into (set (map :name definitions)) (map #(keyword ns-name (name (:name %)))) definitions)
        parents (into #{} (comp (mapcat #(or (:parents %) (when-let [parent (:parent %)] [parent]))) (remove local)
                                (map #(or (refs %) (reject! :external-parent-required)))) definitions)
        types (into #{} (comp (mapcat declared-types) (remove local) (keep refs)) definitions)
        ;; A projected argument can borrow its physical slot from an
        ;; external callee. Do not import arbitrary body references.
        definitions-by-id (into {} (map (fn [d] [(ids/fn-id ns-name (:name d)) d])) definitions)
        targets (into refs (map (fn [[id d]] [(:name d) id])) definitions-by-id)
        ports (into #{} (comp (mapcat #(vals (shared/candidates definitions-by-id targets %))) (remove owners)) definitions)
        deps (reduce (partial merge-with merge) {} (map dependency-for (into (into parents types) ports)))]
    (when (some private-ids (keys (:fns deps))) (reject! :circular-module-dependency))
    [(context/build-context deps) refs]))


(defn- authored-row
  [record]
  ;; Provenance is supplied by the installer. Compare every authored
  ;; column, including the IDs of constructor operands and memberships.
  (into {} (remove (comp nil? val)) (dissoc record :kind :author-id :author-label)))


(defn- compare-derived!
  [{:keys [members bindings] :as expected} records]
  (let [actual (update-vals (group-by :kind records) by-id)
        owners (keys (:fn actual))
        ids-of (fn [by-owner] (into #{} (map :id) (mapcat by-owner owners)))]
    (when-not (and (= (ids-of members) (set (keys (:fn-slot actual))))
                   (= (ids-of bindings) (set (keys (:input-binding actual)))))
      (reject! :derived-record-coverage))
    (doseq [{:keys [kind id] :as row} records]
      (when-not (migration/same-edn? (authored-row row) (authored-row (get-in expected [kind id])))
        (reject! :derived-record-drift)))
    (update-vals actual count)))


(defn- fresh-check
  [dependency-for names ns-ids expected {:keys [patch admission]}]
  (try
    (let [text (:target-text patch)
          {ns-name :namespace defs :fns private-fns :private-fns} (inventory/read-edn "<derived target>" text)
          [dependencies refs] (fresh-environment dependency-for names ns-name (into defs private-fns))
          pin (assoc admission :namespace ns-name :namespace-id (ns-ids ns-name))
          parsed (structured-module/parse-derived dependencies refs (String/.getBytes text StandardCharsets/UTF_8) pin)
          definitions (concat (:definitions parsed) (vals (:private-definitions parsed)))
          provenance (mapcat #(get-in % [:origin-ledger :alias-memberships]) definitions)]
      {:status :matched :counts (compare-derived! expected (into (:records parsed) provenance))})
    (catch clojure.lang.ExceptionInfo error
      {:status :blocked :reason (or (:code (ex-data error)) :unsupported-derived-declaration)})))


(defn check-derived
  "Try each complete preview without its stored owners or their
   bindings. Report exact record parity separately from installed readback."
  [frozen paths candidates-to-check]
  (let [names (dependency-names frozen paths)
        ns-ids (into {} (map (fn [[id path]] [path id])) paths)
        expected {:fn (:fns frozen) :slot (:fields frozen)
                  :fn-slot (by-id (mapcat val (:members frozen))) :input-binding (:bindings frozen)
                  :members (:members frozen) :bindings (group-by :fn-id (vals (:bindings frozen)))}
        graph (assoc frozen :bindings (:bindings expected))
        dependency-for (memoize (fn [parent]
                                  (select-keys (view/collect-frozen parent graph) [:fns :fields :members :bindings])))
        check (partial fresh-check dependency-for names ns-ids expected)]
    (mapv (fn [candidate]
            (cond-> candidate
              (= :preview (:status candidate)) (assoc :derived (check candidate)))) candidates-to-check)))


(defn plan
  "Derive both the verified V2 catalog and the original rows from the same
   approved snapshot. Keep every rejection in the result. No files change."
  [repositories pinned source {:keys [package-names] :as admission}]
  (let [packages (dry/legacy-source-groups repositories pinned)
        names (set package-names)
        uninstalled (remove names (keys packages))]
    (when-not (and (= (count names) (count package-names)) (every? packages names))
      (reject! :source-package-mismatch))
    (let [{:keys [receipt]} (stock/prepare-installation source admission)
          paths (ns-path/path-map (:ns source) "?")
          frozen (codec/with-generated-owners (frozen-graph (:catalog receipt)) paths (set (map :id (:fn source))))
          declarations (candidates source frozen paths (mapcat packages package-names))]
      {:uninstalled-packages (vec (sort uninstalled))
       :source-identities (mapv #(select-keys % [:label :source-identity]) (:repositories pinned))
       :source-fingerprint (:source-fingerprint admission)
       :installation-digest (stock/installation-digest receipt)
       :declarations declarations
       :previews (check-derived frozen paths (previews repositories pinned names declarations (structured-module/reader frozen paths)))})))


(defn- verify-resources!
  [pinned package-names]
  (doseq [{:keys [source-identity packages]} (:repositories pinned)
          {:keys [name path listed]} packages
          :when (contains? package-names name)
          file (cons path listed)]
    (let [[_ relative] (re-matches #"(?:external-packages/[^/]+/)?resources/(packages/.+)" file)
          resource (when relative (io/resource relative))]
      (when-not (and resource (= (get-in source-identity [:file-checksums file])
                                 (ids/digest-hex "SHA-256" (slurp resource :encoding "UTF-8"))))
        (reject! :classpath-source-drift)))))


(defn- browser-signatures
  "Bind the checked browser expressions to the installed identities. Keep
   only field addresses and structural digests. Literal values, references
   and ordered arguments must come from authorized V2 reads at runtime."
  [source catalog signatures]
  (let [storage (versioned/->VersionedStorage (remote/from-bundle source) (:branch catalog))
        functions (filterv #(and (contains? signatures (:id %)) (seq (:parent-ids %))) (:fn catalog))
        owners (mapv :id functions)
        bindings (sp/query-entities storage :binding {:fn-id owners})
        items (sp/query-entities storage :binding-list-item {:binding-id (mapv :id bindings)})
        by-owner (group-by :fn-id bindings)
        protected (when (contains? signatures resolution/root-resolver-id)
                    (resolution/protected-fingerprints (set (map :id (:fn catalog)))))
        proofs (contract/fingerprints {:fns functions :slots (:slot catalog) :fn-slots (:fn-slot catalog)
                                       :bindings bindings :list-items items})]
    (reduce-kv (fn [result id fingerprint]
                 (let [fields (vec (sort (map :slot-id (by-owner id))))]
                   (assoc-in result [id :browser-input]
                             (cond-> {:fields fields :fingerprint fingerprint}
                               (get protected id) (assoc :resolver-fingerprint (get protected id))))))
               signatures proofs)))


(defn- check-original!
  "Offline only, in a fresh compiler JVM with the approved packages on
   its classpath. Run the existing strict type and effects sweep. Never
   transfer the checker's opaque process-local authorization metadata."
  [pinned source catalog package-names frozen]
  (verify-resources! pinned (set package-names))
  (let [packages (loader/load-packages package-names)
        storage (versioned/->VersionedStorage (remote/from-bundle (select-keys source [:ns])) (:branch catalog))
        base (sync/prepare-base-fns-from-packages! packages)
        before (:by-id @(registry/active-rich-types-atom))]
    (when-not (= package-names (mapv :name (:packages packages))) (reject! :source-package-mismatch))
    (sync/check-offline-compositions! storage packages (assoc base :stock-catalog catalog) false)
    (verify-resources! pinned (set package-names))
    (let [compiled (apply dissoc (:by-id @(registry/active-rich-types-atom)) (keys before))
          signatures (browser-signatures source catalog (update-vals compiled structured-types/project))]
      (structured-types/verify! frozen (:fn-defs packages) signatures)
      signatures)))


(defn- check-closure!
  [results modules]
  (let [owners (filter #(or (:code %) (:private-error %)) results)
        blocked (remove (comp #{:preview :unchanged} :status) modules)]
    (when (or (seq owners) (seq blocked))
      (throw (ex-info "Cannot publish incomplete package inputs"
                      {:code :incomplete-closure
                       :blocked-owners (count owners)
                       :blocked-modules (count blocked)
                       :owners (mapv #(select-keys % [:id :definition :code :private-error]) (take 10 owners))
                       :modules (mapv #(select-keys % [:repository :path :reason]) (take 10 blocked))})))))


(defn compile-closure
  "Compile the complete authorized package set for a cold V2 load. A separate
   installation digest admits the receipt. Original input is used only here,
   for identity recovery and the before/after comparison. Resolve every source
   against the pinned checkout and verify the resulting closure before publishing."
  [repositories pinned source receipt {:keys [source-fingerprint package-names branch-id installation-digest]}]
  (when-not (= source-fingerprint (migration/fingerprint source)) (reject! :source-drift))
  (let [catalog (stock/installed-catalog receipt installation-digest package-names branch-id)
        packages (dry/legacy-source-groups repositories pinned)
        names (set package-names)
        paths (ns-path/path-map (:ns source) "?")
        frozen (codec/with-generated-owners (frozen-graph catalog) paths (set (map :id (:fn source))))]
    (when-not (and (seq names) (= (count names) (count package-names)) (every? packages names))
      (reject! :source-package-mismatch))
    (let [results (candidates source frozen paths (mapcat packages package-names))
          modules (previews repositories pinned names results (structured-module/reader frozen paths))]
      (check-closure! results modules)
      (let [signatures (check-original! pinned source catalog package-names frozen)
            {:keys [payload sha256]} (layout/pack frozen paths modules signatures)
            files (into (sorted-map) (for [{:keys [path patch]} modules]
                                       [path (String/.getBytes (:target-text patch) StandardCharsets/UTF_8)]))]
        (let [loaded (layout/load-sources payload sha256 files)]
          (when-not (migration/same-edn? signatures (:signatures loaded))
            (reject! :signature-drift))
          (stock/verify-linked! catalog (:graph loaded)))
        {:files files :payload payload :sha256 sha256 :installation-digest installation-digest}))))


(defn- publish!
  [output {:keys [files payload sha256 installation-digest]}]
  (let [destination (fs/absolutize output)
        temp (fs/create-temp-dir {:dir (fs/parent destination) :prefix ".structured-packages-"})]
    (try
      (when (fs/exists? destination) (reject! :output-exists))
      (doseq [[path contents] files]
        (let [relative (fs/path path)]
          (when-not (and (fs/relative? relative) (= relative (Path/.normalize relative))
                         (not-any? #{"." ".."} (map str relative))
                         (= "fns.edn" (str (fs/file-name relative))))
            (reject! :invalid-module-path))
          (let [file (io/file (str temp) path)]
            (io/make-parents file)
            (io/copy contents file))))
      (io/copy payload (io/file (str temp) "layout.edn.gz"))
      (Files/move temp destination (make-array CopyOption 0))
      {:sha256 sha256 :installation-digest installation-digest :module-count (count files)}
      (finally
        (when (fs/exists? temp) (fs/delete-tree temp))))))


(defn stage-closure!
  "Write compiled resources to a new directory. Pass the returned SHA-256
   to the deployment separately. Never load a pin from the directory itself."
  [output repositories pinned source receipt admission]
  (when (fs/exists? output) (reject! :output-exists))
  (publish! output (compile-closure repositories pinned source receipt admission)))


(defn- read-file
  [file]
  (artifact/read-one (io/reader file :encoding "UTF-8")))


(defn- read-source
  [snapshot]
  (with-open [stream (io/input-stream snapshot)
              gzip (GZIPInputStream. stream)]
    (:source (read-file gzip))))


(defn stage-command!
  "stage-stock SNAPSHOT.edn.gz RECEIPT.edn ADMISSION.edn NEWDIR --repo LABEL PATH ..."
  [[snapshot receipt-file approval output & args]]
  (when-not (and output (seq args)) (reject! :missing-stage-arguments))
  (when (fs/exists? output) (reject! :output-exists))
  (let [repositories (inventory/cli-repositories args)
        admission (read-file approval)]
    (when-not (and (map? admission)
                   (every? #(some? (get admission %)) [:source-fingerprint :installation-digest :package-names :branch-id]))
      (reject! :missing-stage-admission))
    (let [receipt (read-file receipt-file)
          source (read-source snapshot)]
      (assoc (stage-closure! output repositories (inventory/inventory repositories) source receipt admission)
             :status :complete :exit-code 0))))


(defn publish-fresh!
  "Publish a verified fresh image and its matching linked modules atomically."
  [output closure {:keys [snapshot receipt fingerprint]}]
  (let [destination (fs/absolutize output)
        temp (fs/create-temp-dir {:dir (fs/parent destination) :prefix ".structured-release-"})]
    (try
      (when (fs/exists? destination) (reject! :output-exists))
      (let [report (publish! (fs/path temp "modules") closure)]
        (doseq [[file value] [["image.edn" snapshot] ["receipt.edn" receipt]]]
          (with-open [writer (io/writer (io/file (str temp) file) :encoding "UTF-8")]
            (artifact/write-one! writer value)))
        (Files/move temp destination (make-array CopyOption 0))
        (assoc report :image-fingerprint fingerprint))
      (finally
        (when (fs/exists? temp) (fs/delete-tree temp))))))


(defn stage-fresh-command!
  "stage-fresh SNAPSHOT.edn.gz ADMISSION.edn NEWDIR --repo LABEL PATH ...
   Produce a single complete release for a new database. Never write the
   deployment pins into the bundle they authenticate."
  [[snapshot approval output & args]]
  (when-not (and output (seq args)) (reject! :missing-stage-arguments))
  (when (fs/exists? output) (reject! :output-exists))
  (let [repositories (inventory/cli-repositories args)
        admission (read-file approval)
        pinned (inventory/inventory repositories)
        source (read-source snapshot)
        release ((requiring-resolve 'graphden.input.fresh-stock/prepare) source admission)
        closure (compile-closure repositories pinned source (:receipt release)
                                 (assoc admission :installation-digest (:digest release)))]
    (assoc (publish-fresh! output closure release) :status :complete :exit-code 0)))
