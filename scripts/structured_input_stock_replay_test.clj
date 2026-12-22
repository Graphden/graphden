(ns structured-input-stock-replay-test
  (:require
    [babashka.fs :as fs]
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is testing]]
    [graphden.input.artifact-edn :as artifact]
    [graphden.input.callback-map :as callback]
    [graphden.input.context :as context]
    [graphden.input.migration :as migration]
    [graphden.input.provision :as provision]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-layout :as layout]
    [structured-input-inventory :as inventory]
    [structured-input-stock-replay :as replay]
    [structured-input-subset :as subset]))


(deftest replay-preserves-absent-and-empty-inputs
  (let [[owner empty-id populated-id bare] (repeatedly 4 random-uuid)
        member {:id (random-uuid) :fn-id populated-id :slot-id (random-uuid) :position 0}
        graph (#'replay/frozen-graph {:fn [{:id owner :input-type-fn-id empty-id}
                                           {:id (random-uuid) :input-type-fn-id populated-id}
                                           {:id empty-id} {:id populated-id} {:id bare}]
                                      :fn-slot [member]})]
    (is (= [] (get-in graph [:members empty-id])))
    (is (= [member] (get-in graph [:members populated-id])))
    (is (not (contains? (:members graph) bare)))))


(deftest original-body-check-includes-lifted-list-operands
  (let [parent (random-uuid)
        root (ids/fn-id "demo" :root)
        child (ids/fn-id "demo" :child)
        ns-id (random-uuid)
        owner (fn [id label] {:kind :fn :id id :namespace-id "demo" :name label :parent-ids [parent]})
        outer (owner root "root")
        inner (owner child "child")
        edge {:kind :binding :fn-id root :id (random-uuid) :slot-id (random-uuid) :list-closed true}
        item {:kind :binding-list-item :binding-id (:id edge) :id (random-uuid) :position 0 :ref-fn-id child}
        literal {:kind :binding :id (random-uuid) :fn-id child :slot-id (random-uuid) :value-present true :value {"key" nil}}
        group {:source {:namespace "demo" :name :root} :rows [outer edge item]}
        captured (#'replay/with-inline-rows {child [inner literal]} group)
        original {:fn [(assoc outer :namespace-id ns-id) (assoc inner :namespace-id ns-id)]
                  :binding [edge literal] :binding-list-item [item]}
        check #(#'replay/proposal (#'replay/original-index %) {ns-id "demo"} identity captured)]
    (is (= root (:proposed (check original))))
    (is (= [{:id child :body child}] (:generated (check original))))
    (doseq [changed [(assoc-in original [:binding 1 :value] {:key nil})
                     (assoc-in original [:binding-list-item 0 :position] 1)
                     (assoc-in original [:fn 0 :parent-ids] [])
                     (update original :binding pop)
                     (update original :binding conj (assoc literal :id (random-uuid)))]]
      (is (= :original-declaration-drift (:code (check changed)))))))


(deftest standalone-proof-requires-complete-membership-and-binding-parity
  (let [ns-id (random-uuid)
        root (ids/fn-id "demo" :root)
        child (ids/fn-id "demo" :child)
        slot (ids/slot-id root :value)
        origin {:id (ids/fn-slot-id root slot) :fn-id root :slot-id slot :position 0}
        member (fn [id] (migration/input-membership-record {:id id} origin))
        owner (fn [id label parents]
                {:id id :name label :parent-ids parents :namespace-id ns-id
                 :input-type-fn-id (:id (migration/input-type-record {:id id}))})
        edge (ids/binding-id child slot)
        graph (context/build-context
                {:fns (into {} (map (juxt :id identity))
                            [(owner root "root" []) (owner child "child" [root])
                             {:id (ids/primitive-fn-id :text) :name "text" :parent-ids []}
                             (migration/input-type-record {:id root}) (migration/input-type-record {:id child})])
                 :fields {slot {:id slot :name "value" :type-fn-id (ids/primitive-fn-id :text) :required true}}
                 :members (group-by :fn-id [(member root) (member child)])
                 :bindings {edge {:id edge :fn-id child :scope-path [] :target-path [slot]
                                  :expression-kind "value" :value-present true :value "Ada"}}})
        text (pr-str {:input-format 2 :namespace "demo"
                      :fns [{:name :child :parent :root :input {:value {:type :text :required true}}
                             :bind {:value [:value "Ada"]}}]})
        preview {:status :preview :admission {:sha256 (ids/digest-hex "SHA-256" text)} :patch {:target-text text}}
        check #(get-in (replay/check-derived % {ns-id "demo"} [preview]) [0 :derived])
        extra (random-uuid)]
    (is (= {:status :matched :counts {:fn 2 :fn-slot 1 :input-binding 1}} (check graph)))
    (is (= :derived-record-drift (:reason (check (assoc-in graph [:bindings edge :value] "Bea")))))
    (is (= :derived-record-coverage (:reason (check (assoc-in graph [:bindings extra] {:id extra :fn-id child})))))
    (is (= :derived-record-coverage (:reason (check (update graph :members dissoc (:fn-id (member child)))))))))


(deftest declaration-references-exclude-field-names-and-literals
  (let [types #'replay/declared-types]
    (is (= #{:external/entry} (types {:type {:key [:list :external/entry] :value :text}})))
    (is (= #{:request :reply} (types {:configure {[:callback] {:type [:fn {:arg :request} :reply]}}})))
    (is (= #{:external/name}
           (types {:input {:field {:type :external/name :default :literal :required false}} :return-type :int})))
    (is (= #{} (types {:parent :base :input {:name {:type :text}} :bind {:name [:value :literal]}})))))


(deftest generated-compositions-are-checked-once-per-module
  (let [helper (random-uuid)
        owners {["demo" :_private] helper}
        entries (mapv (fn [label] {:definition ["demo" label] :id (random-uuid)}) [:first :second])
        run #(#'replay/private-helpers % owners entries)
        result (run identity)
        failed (run (fn [_] (throw (ex-info "invalid" {:code :invalid-body}))))]
    (is (= [{:id helper :body helper}] (mapcat :generated result)))
    (is (= owners (:private-origins (last result))))
    (is (= :invalid-body (:private-error (last failed))))
    (is (not-any? :code failed))))


(deftest cold-compiler-checks-independent-source-and-installation-pins
  (let [source {:fn [{:id (random-uuid)}]}
        branch (random-uuid)
        receipt {:format :graphden/stock-installation-v1 :catalog {:branch branch} :package-names ["test"]}
        admission {:source-fingerprint (migration/fingerprint source) :installation-digest "wrong"
                   :package-names ["test"] :branch-id branch}
        failure (fn [original]
                  (try (replay/compile-closure [] {} original receipt admission) nil
                       (catch clojure.lang.ExceptionInfo error (:code (ex-data error)))))]
    (is (= :source-drift (failure {:fn []})))
    (is (= :stock-installation-mismatch (failure source)))))


(deftest release-files-round-trip-with-an-external-pin
  (let [temp (fs/create-temp-dir)
        output (str (fs/path temp "artifacts"))
        path "resources/packages/example/nested/module/fns.edn"
        text (pr-str {:input-format 2 :namespace "example.module"
                      :fns [{:name :answer :input {} :return-type :int}]})
        source (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)
        entry {:path path :admission {:sha256 (ids/digest-hex "SHA-256" text) :generated-ids []}}
        graph {:fns {} :fields {} :members {} :bindings {}}
        package (assoc (layout/pack graph {} [entry]) :files {path source})]
    (try
      (is (thrown? clojure.lang.ExceptionInfo
            (#'replay/publish! output (assoc package :files {"../fns.edn" source}))))
      (is (not (fs/exists? output)))
      (let [destination (str (fs/path temp "fresh"))
            snapshot {:branch [{:id (random-uuid)}]}
            receipt {:catalog {:branch (get-in snapshot [:branch 0 :id])}}
            release {:snapshot snapshot :receipt receipt :fingerprint (migration/fingerprint snapshot)}
            publish #(#'replay/publish-fresh! destination (assoc package :installation-digest "approved") release)]
        (with-redefs [artifact/write-one! (fn [_ _] (throw (java.io.IOException. "Interrupted")))]
          (is (thrown? java.io.IOException (publish))))
        (is (not (fs/exists? destination)))
        (let [report (publish)
              {:keys [payload files]} (layout/read-directory (str (fs/path destination "modules")))]
          (is (= (:fingerprint release) (:image-fingerprint report)))
          (is (= "approved" (:installation-digest report)))
          (is (= graph (select-keys (layout/load-pinned payload (:sha256 report) files) (keys graph))))
          (is (= snapshot (artifact/read-one (io/reader (io/file destination "image.edn")))))
          (is (= receipt (artifact/read-one (io/reader (io/file destination "receipt.edn")))))
          (is (thrown? clojure.lang.ExceptionInfo (publish)))))
      (let [{:keys [sha256 module-count]} (#'replay/publish! output package)
            {:keys [payload files]} (layout/read-directory output)]
        (is (= 1 module-count))
        (is (= graph (select-keys (layout/load-pinned payload sha256 files) (keys graph))))
        (is (thrown? clojure.lang.ExceptionInfo (#'replay/publish! output package)))
        (spit (io/file output "extra.edn") "{}")
        (is (thrown? clojure.lang.ExceptionInfo
              (layout/load-pinned payload sha256 (:files (layout/read-directory output))))))
      (finally (fs/delete-tree temp)))))


(deftest staging-command-requires-independent-approval
  (let [temp (fs/create-temp-dir)
        path #(str (fs/path temp %))
        args [(path "snapshot.gz") (path "receipt") (path "approval") (path "output") "--repo" "source" (str temp)]
        approval {:source-fingerprint "original" :installation-digest "installation"
                  :package-names ["demo"] :branch-id (random-uuid)}]
    (try
      (spit (path "approval") "{}")
      (is (= :missing-stage-admission
             (try (with-redefs [inventory/inventory (constantly {})] (replay/stage-command! args))
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (spit (path "approval") (pr-str approval))
      (spit (path "receipt") "{:catalog {}}")
      (with-open [out (java.util.zip.GZIPOutputStream. (io/output-stream (path "snapshot.gz")))]
        (spit out "{:source {:fn []}}"))
      (is (= :source-drift
             (try (with-redefs [inventory/inventory (constantly {})] (replay/stage-command! args))
                  (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (is (not (fs/exists? (path "output"))))
      (finally (fs/delete-tree temp)))))


(deftest incomplete-closure-identifies-failing-sources-without-copying-bodies
  (let [owner {:id (random-uuid) :code :original-declaration-drift :proposed {:value "private"}}
        blocked {:path "demo/fns.edn" :status :blocked :reason :generated-body-drift :patch "private"}
        failure (try (#'replay/check-closure! (repeat 11 owner) [blocked {:status :preview}])
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (is (= {:code :incomplete-closure :blocked-owners 11 :blocked-modules 1
            :owners (vec (repeat 10 (dissoc owner :proposed)))
            :modules [(select-keys blocked [:path :reason])]}
           failure))))


(deftest package-extraction-follows-structural-rows-and-refuses-foreign-references
  (let [[owner input member field element writer native foreign] (repeatedly 8 random-uuid)
        catalog {:fn [{:id owner :input-type-fn-id input} {:id input}
                      {:id native} {:id foreign} {:id element}]
                 :fn-slot [{:id member :fn-id input :slot-id field}]
                 :slot [{:id field :type-fn-id element}]
                 :input-binding [{:id writer :fn-id owner :ref-fn-id native :target-path [field]}]}
        owners {owner "web" native "core" foreign "app"}
        retained #(subset/retained-ids % owners #{"core" "web"})]
    (is (= #{owner input member field element writer native} (retained catalog)))
    (let [carrier (random-uuid)
          encoded (-> catalog
                      (update :fn conj {:id carrier})
                      (assoc-in [:fn 0 :constraint] ["graphden.input/callback-envelope/2" [[(str writer) (str native) (str carrier) [(str writer)]]]]))]
      (is (contains? (retained encoded) carrier))
      (is (thrown? clojure.lang.ExceptionInfo
            (retained (assoc-in encoded [:fn 0 :constraint 1 0 1] (str foreign))))))
    (doseq [location [[:fn 0 :return-type-fn-id] [:slot 0 :type-fn-id]
                      [:input-binding 0 :ref-fn-id] [:input-binding 0 :resolver-fn-id]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"independent package set"
            (retained (assoc-in catalog location foreign)))))))


(deftest package-extraction-verifies-incoming-callback-edges-before-skipping-them
  (let [[handler route carrier local] (repeatedly 4 random-uuid)
        writer (callback/route-writer-id route)
        receipt [(str writer) (str route) (str carrier) [(str local)]]
        catalog {:fn [{:id handler :constraint ["graphden.input/callback-envelope/2" [receipt]]}
                      {:id route} {:id carrier}]
                 :input-binding [{:id writer :fn-id route :expression-kind "ref" :ref-fn-id handler}
                                 {:id local :fn-id handler}]}
        owners {handler "web" route "app"}
        retained #(subset/retained-ids % owners #{"web"})]
    (is (= #{handler local carrier} (retained catalog)))
    (is (= #{handler local carrier route writer} (subset/retained-ids catalog owners #{"web" "app"})))
    (doseq [[key value] [[:fn-id handler] [:expression-kind "literal"] [:ref-fn-id carrier]]]
      (is (thrown? clojure.lang.ExceptionInfo (retained (assoc-in catalog [:input-binding 0 key] value)))))
    (testing "a forward reference to the same caller is still a dependency"
      (is (thrown? clojure.lang.ExceptionInfo (retained (assoc-in catalog [:fn 0 :constraint 1 0 2] (str route)))))
      (is (thrown? clojure.lang.ExceptionInfo (retained (assoc-in catalog [:input-binding 1 :ref-fn-id] route)))))))


(deftest test-releases-share-verification-and-publish-together
  (let [temp (fs/create-temp-dir)
        path #(str (fs/path temp %))
        args (mapv path ["source.edn" "requests.edn" "output"])
        [manifest requests output] args
        checks (atom [])
        published (atom [])
        pins {:sha256 "layout" :image-fingerprint "image" :installation-digest "receipt"}]
    (try
      (spit manifest (pr-str {["core" "storage" "web"] (assoc pins :directory "source")}))
      (with-redefs [provision/verified-release (fn [params] (swap! checks conj params) :verified)]
        (with-redefs-fn
          {#'subset/publish-subset!
           (fn [verified packages dir]
             (is (= :verified verified))
             (swap! published conj packages)
             (fs/create-dir dir)
             (when (= 2 (count @published)) (throw (java.io.IOException. "second release failed")))
             (assoc pins :module-count 1))}
          (fn []
            (spit requests "[]")
            (is (thrown? clojure.lang.ExceptionInfo (subset/stage-tests! args)))
            (spit requests "[[\"core\" \"web\" \"app\"]]")
            (is (thrown? clojure.lang.ExceptionInfo (subset/stage-tests! args)))
            (is (empty? @checks))
            (spit requests "[[\"core\"] [\"core\"] [\"core\" \"web\"]]")
            (is (thrown? java.io.IOException (subset/stage-tests! args)))
            (is (not (fs/exists? output)))
            (is (= [["source" "layout" "image" "receipt" "core" "storage" "web"]] @checks))
            (let [{:keys [manifest release-count]} (subset/stage-tests! args)
                  entries (artifact/read-one (io/reader manifest))]
              (is (= 2 release-count (count entries)))
              (is (= 2 (count @checks)))
              (is (= (set @published) (set (keys entries))))
              (doseq [[_ {:keys [directory] :as entry}] entries]
                (is (= pins (dissoc entry :directory)))
                (is (and (fs/absolute? directory) (fs/directory? directory))))
              (is (thrown? clojure.lang.ExceptionInfo (subset/stage-tests! args)))
              (is (= 2 (count @checks)))))))
      (finally (fs/delete-tree temp)))))


(deftest full-package-selection-keeps-unreferenced-stock-rows
  (let [packages ["core" "web"]
        receipt {:package-names packages :catalog {:slot [{:id (random-uuid)}]}}
        original {:closure {:payload (byte-array [1 2]) :sha256 "layout"}
                  :release {:receipt receipt :snapshot {:slot (get-in receipt [:catalog :slot])}}}
        verified {:original original}]
    (with-redefs-fn {#'replay/publish-fresh! (fn [output closure release] [output closure release])
                     #'subset/extract (fn [checked selected]
                                        (is (identical? verified checked))
                                        {:closure :derived :release selected})}
      #(do
         (is (= ["out" (:closure original) (:release original)]
                (#'subset/publish-subset! verified packages "out")))
         (doseq [selection [["core"] ["web" "core"]]]
           (is (= ["out" :derived selection]
                  (#'subset/publish-subset! verified selection "out"))))))))
