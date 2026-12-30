(ns graphden.packages.export-test
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.input.native-declaration :as native]
    [graphden.packages.export :as export]
    [graphden.packages.records :as records]
    [graphden.packages.records.parse :as parse]
    [graphden.packages.records.wire :as wire]
    [graphden.storage.protocol.core :as sp]))


(defn- norm
  "Records as an order-insensitive, key-order-insensitive set."
  [records]
  (set (map #(into (sorted-map) %) records)))


(defn- roundtrips-exactly?
  "True iff `fns` survives parse → export → parse with identical
   records."
  [fns]
  (= (norm (parse/parse-module fns))
     (norm (parse/parse-module (export/records->fn-defs (parse/parse-module fns))))))


(defn- diff-report
  [fns]
  (let [a (norm (parse/parse-module fns))
        b (norm (parse/parse-module (export/records->fn-defs (parse/parse-module fns))))]
    {:only-orig (remove b a) :only-rt (remove a b)}))


;; =============================================================================
;; Type-row roles
;; =============================================================================

(deftest roundtrip-type-rows
  (let [fns [{:name :user-shape :namespace "ex" :type {:nm :text :age :int} :description "u"}
             {:name :pos-int :namespace "ex" :refine {:base :int :constraint [:> 0]}}
             {:name :int-list :namespace "ex" :list :int}
             {:name :str-or-int :namespace "ex" :union [:text :int]}
             {:name :smap :namespace "ex" :map {:key :text :value :int}}
             {:name :pair :namespace "ex" :tuple [:text :int]}
             {:name :result :namespace "ex" :variant [:ok :int :err :text]}
             {:name :handler-t :namespace "ex" :fn-type [{:request :int} :text]}]]
    (is (roundtrips-exactly? fns) (pr-str (diff-report fns)))))


(deftest inline-set-domains-retain-their-record-identities
  (doseq [shape [[:set :text] [:union :null [:set :keyword]] [:tuple :int [:set :text]]]]
    (let [defs [{:name :unique :namespace "ex" :input {:xs {:type shape}} :return-type shape}]
          exported (first (export/records->fn-defs (parse/parse-module defs)))]
      (is (native/module? {:namespace "ex" :input-format 2 :fns [(dissoc exported :namespace)]}))
      (is (= shape (:return-type exported)))
      (is (roundtrips-exactly? defs) (pr-str (diff-report defs))))))


(deftest native-export-preserves-optional-fields-and-explicit-purity
  (let [definition {:name :lookup :namespace "example" :return-type :text :expects-effects #{}
                    :input {:options {:type {:tag :text} :required false :description "Search options"}}}
        rows (parse/parse-module [definition])
        exported (export/records->fn-defs rows)]
    (is (= [definition] exported))
    (is (native/module? {:namespace "example" :input-format 2 :fns [(dissoc (first exported) :namespace)]}))
    (is (= (norm rows) (norm (parse/parse-module exported))))))


(deftest stored-field-type-survives-without-parser-metadata
  (let [shape '[:union :null [:map a :any] [:list :any] [:set :any]]
        defs [{:name :custom-read :namespace "example" :input {:coll {:type shape}} :return-type :any}]
        rows (parse/parse-module defs)]
    (is (= shape (get-in (export/records->fn-defs rows) [0 :input :coll :type])))
    (is (= shape (get-in (export/records->fn-defs (mapv #(with-meta % nil) rows)) [0 :input :coll :type])))
    (is (roundtrips-exactly? defs) (pr-str (diff-report defs)))))


(deftest legacy-named-callable-roundtrip-retains-row-and-slot-identities
  (let [shape [:fn {:request :int} :text]
        fns [{:name :handler :namespace "ex" :fn-type (vec (rest shape))}]
        rows (parse/parse-module fns)
        exported (export/records->fn-defs rows)
        reparsed (parse/parse-module exported)
        anonymous-id (records/anonymous-fn-id
                       (records/digest-hex "SHA-1" (pr-str shape)))]
    (is (roundtrips-exactly? fns) (pr-str (diff-report fns)))
    (is (= (set (map :id rows)) (set (map :id reparsed))))
    (is (some #(= anonymous-id (:id %)) rows))
    (is (= (vec (rest shape)) (:fn-type (first exported))))))


(deftest callable-source-export-retains-execution-contracts
  (doseq [execution [:unknown #{} #{:jvm-server :browser-main} [:execution-var 'E]]]
    (let [fns [{:name :callback :namespace "ex"
                :fn-type [{:x 'a} 'a #{:db} execution]}]
          rows (parse/parse-module fns)
          exported (export/records->fn-defs rows)]
      (is (roundtrips-exactly? fns) (pr-str (diff-report fns)))
      (is (= [{:x 'a} 'a #{:db} execution] (:fn-type (first exported)))))))


(deftest standalone-export-refuses-to-truncate-a-composed-body
  (doseq [row [{:kind :fn :parent-ids [(random-uuid)]}
               {:kind :fn :input-type-fn-id (random-uuid)}
               {:kind :input-binding :target-path [(random-uuid)]}]]
    (is (= :expected-declarations
           (try (export/records->fn-defs [row])
                (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))))


(deftest wire-edn-text-roundtrip
  ;; The EDN TEXT boundary: `pr-str` of an `@`-qualified or empty-ns
  ;; keyword is unreadable, so `encode-unreadable-kws` spells them
  ;; `#graphden/ref` and `wire-readers` decodes back to the SAME
  ;; keywords. Everything readable passes through untouched.
  (let [form {:fns [{:name :caller
                     :parent :dup-base
                     :bind {:a [:ref (keyword "lib@1-2-0.sub" "same-name")]
                            :b [:ref (keyword "" "same-name")]
                            :c [:ref :ns-b/plain-qualified]
                            :d [:value :bare]
                            :e [:ref (keyword "lib@1-2-0.sub" "other")]
                            :f [:value [(keyword "lib@1-2-0" "in-vector") :bare-2]]}}]}
        text (pr-str (wire/encode-unreadable-kws form))
        back (edn/read-string {:readers wire/wire-readers} text)]
    (testing "the printed text carries the tag, not the raw @ keyword"
      (is (str/includes? text "#graphden/ref \"lib@1-2-0.sub/same-name\""))
      (is (str/includes? text "#graphden/ref \"/same-name\""))
      (is (not (str/includes? text ":lib@"))))
    (testing "reading the text back restores the exact original form"
      (is (= form back)))
    (testing "plain EDN read of the text does NOT throw (tag is the only carrier)"
      (is (some? (edn/read-string {:readers wire/wire-readers} text))))))


;; --------------------------------------------------------------------------
;; constraint-type-ns — namespace-aware resolution of a constraint type-name.
;; Guards the dependency scan against last-write-wins misclassification of a
;; type-name that is DUPLICATED across namespaces (ADR-identity-model stage 5:
;; names are per-namespace). A plain `{name → ns}` index would pick whichever
;; ns happened to be indexed last; this resolver mirrors sync (own-ns wins,
;; else the sole ns, else prefer an external one so a dep is never dropped).
;; --------------------------------------------------------------------------

(deftest constraint-type-ns-is-namespace-aware
  (let [resolve* #'export/constraint-type-ns
        root "dup.pkg"
        ;; :widget defined in the owner's OWN ns AND externally; :mixed in an
        ;; internal sub-ns AND externally; :gadget only externally; :inside
        ;; only in a sub-ns; :solo only in the owner ns.
        name->nss {:widget #{"dup.pkg" "ext.lib"}
                   :mixed  #{"dup.pkg.sub" "ext.lib"}
                   :gadget #{"ext.lib"}
                   :inside #{"dup.pkg.sub"}
                   :solo   #{"dup.pkg"}}]
    (testing "the fn's OWN namespace wins over a same-named external sibling"
      ;; deterministic — a last-write-wins map could return \"ext.lib\" instead
      (is (= "dup.pkg" (resolve* name->nss root :widget "dup.pkg"))))
    (testing "a sole external definition resolves external (a real dep)"
      (is (= "ext.lib" (resolve* name->nss root :gadget "dup.pkg"))))
    (testing "a sole internal sub-ns definition resolves internal (not a dep)"
      (is (= "dup.pkg.sub" (resolve* name->nss root :inside "dup.pkg"))))
    (testing "duplicated across the subtree boundary, owner elsewhere → the EXTERNAL ns is preferred so the dep is never silently dropped"
      (is (= "ext.lib" (resolve* name->nss root :mixed "other.pkg"))))
    (testing "unknown / qualified names resolve to nil (classified non-external, as before)"
      (is (nil? (resolve* name->nss root :absent "dup.pkg"))))))


(deftest registry-dependencies-batch-exact-visible-coordinates
  (doseq [n [0 1 4 16]]
    (let [calls (atom [])
          versions (mapv #(hash-map :ns-root (str "lib" %) :version (str "1." %) :name (str "pkg" %)) (range n))
          paths (mapv #(str "lib" % "@1-" % ".sub") (range n))
          storage #_{:clj-kondo/ignore [:missing-protocol-method]}
          (reify sp/StorageCRUD
            (query-entities
              [_ entity where]
              (swap! calls conj [entity where])
              ;; SQL IN predicates can return crossed pairs or multiple
              ;; package names for the same namespace and version.
              (concat (reverse versions)
                      [{:ns-root "lib0" :version "1.0" :name "second"}
                       {:ns-root "lib0" :version "1.1" :name "crossed"}])))
          result (#'export/package-deps-from-namespaces storage (concat ["plain"] paths paths))]
      (is (= (mapv #(select-keys % [:name :version]) versions) result))
      (is (= (if (zero? n) 0 1) (count @calls)))
      (when (pos? n)
        (is (= [:package-version {:ns-root (mapv :ns-root versions) :version (mapv :version versions)}]
               (first @calls)))))))
