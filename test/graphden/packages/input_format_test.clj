(ns ^:serial graphden.packages.input-format-test
  "Serial because the synthetic resource provider replaces io/resource.
   These tests load only tiny fixtures, never the application's packages."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is]]
    [graphden.packages.loaded :as loaded]
    [graphden.packages.loader :as loader]
    [graphden.packages.primitive-input :as primitive]
    [graphden.packages.records.ids :as ids]
    [graphden.packages.structured-layout :as layout])
  (:import
    (java.nio.file
      Files)))


(def ^:dynamic *on-effect* nil)


(defn record-effect!
  []
  (*on-effect*))


(defn- with-sources
  [sources f]
  (let [root (java.nio.file.Path/.toFile (Files/createTempDirectory "graphden-format-test-" (make-array java.nio.file.attribute.FileAttribute 0)))
        resource io/resource
        reads (atom [])]
    (try
      (doseq [[path content] sources]
        (let [file (io/file root path)]
          (io/make-parents file)
          (spit file content)))
      (binding [loaded/*roster-override* (atom [])]
        (with-redefs [io/resource (fn [path]
                                    (if (str/starts-with? path "packages/format-fixture-")
                                      (do
                                        (swap! reads conj path)
                                        (let [file (io/file root path)]
                                          (when (java.io.File/.isFile file) (java.net.URI/.toURL (java.io.File/.toURI file)))))
                                      (resource path)))]
          (f {:root root :reads reads})))
      (finally
        (when (find-ns 'graphden.packages.input-format-fixture)
          (remove-ns 'graphden.packages.input-format-fixture))
        (doseq [file (reverse (file-seq root))] (io/delete-file file))))))


(defn- package-source
  [modules dependencies]
  (pr-str {:name "format-fixture-main" :version "1.0.0"
           :modules modules :dependencies dependencies}))


(def ^:private impl-source
  (str "(ns graphden.packages.input-format-fixture)\n"
       "(graphden.packages.input-format-test/record-effect!)\n"
       "(def impls {:echo (fn [args _ctx] (:x args))})"))


(def ^:private early-source
  (pr-str {:namespace "format.fixture"
           :fns [{:name :echo :args {:x :int} :return-type :int}]}))


(defn- input-format-error
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest late-unsupported-header-prevents-all-earlier-implementation-effects
  (doseq [input-format [2 19 nil "2"]
          across-dependency? [false true]]
    (let [effects (atom 0)
          early-package (if across-dependency? "format-fixture-dep" "format-fixture-main")
          early-root (str "packages/" early-package "/")
          sources (cond-> {"packages/format-fixture-main/package.edn"
                           (package-source (if across-dependency? ["late"] ["early" "late"])
                                           (if across-dependency? ["format-fixture-dep"] []))
                           (str early-root "early/fns.edn") early-source
                           (str early-root "early/impls.clj") impl-source
                           ;; Invalid legacy keys would fail the old validator:
                           ;; the header must win, before validation or eval.
                           "packages/format-fixture-main/late/fns.edn"
                           (pr-str {:input-format input-format :fns [{:name :late "bad-key" 1}]})}
                    across-dependency?
                    (assoc "packages/format-fixture-dep/package.edn"
                           (pr-str {:name "format-fixture-dep" :version "1.0.0" :modules ["early"]})))]
      (binding [*on-effect* #(swap! effects inc)]
        (with-sources sources
          (fn [{:keys [reads]}]
            (let [failure (input-format-error #(loader/load-packages ["format-fixture-main"]))]
              (is (= :package-error/input-format (:type failure)))
              (is (= "packages/format-fixture-main/late/fns.edn" (:path failure)))
              (is (zero? @effects))
              (is (not-any? #(str/ends-with? % "/impls.clj") @reads))
              (is (empty? (loaded/read-roster))))))))))


(deftest valid-v1-consumes-the-validated-snapshot-and-only-requested-closure
  (doseq [explicit-version? [false true]]
    (let [effects (atom 0)
          late-source (cond-> {:namespace "format.fixture"
                               :fns [{:name :later :parent :echo
                                      :args {:x 3 :input {:value {:bind 1 :input 2}}
                                             :bind {:value false}}}]}
                        explicit-version? (assoc :input-format 1))
          late-path "packages/format-fixture-main/late/fns.edn"]
      (with-sources {"packages/format-fixture-main/package.edn" (package-source ["early" "late"] [])
                     "packages/format-fixture-main/early/fns.edn" early-source
                     "packages/format-fixture-main/early/impls.clj" impl-source
                     late-path (pr-str late-source)
                     "packages/format-fixture-unrequested/package.edn" "malformed"}
        (fn [{:keys [root reads]}]
          (binding [*on-effect* (fn []
                                  (swap! effects inc)
                                  ;; The source validated earlier remains the
                                  ;; source used later, even if a file changes.
                                  (spit (io/file root late-path)
                                        "{:input-format 2 :fns []}"))]
            (let [result (loader/load-packages ["format-fixture-main"])
                  echo (get-in result [:base-fn-defs :echo])
                  later (first (:fn-defs result))]
              (is (= 1 @effects))
              (is (= 7 ((:impl echo) {:x 7} nil)))
              (is (= {:x {:type :int :required true}} (:args echo)))
              (is (= :later (:name later)))
              (is (= {:x 3 :input {:value {:bind 1 :input 2}} :bind {:value false}}
                     (:args later)))
              (is (= late-path (:source-file later)))
              (is (= 1 (count (loaded/read-roster))))
              (is (= 1 (count (filter #{late-path} @reads))))
              (is (= 1 (count (filter #{"packages/format-fixture-main/package.edn"} @reads))))
              (is (not-any? #(str/includes? % "unrequested") @reads)))))))))


(deftest unversioned-and-v1-structured-forms-cannot-bypass-guard
  (doseq [explicit-version? [false true]
          key [:input :bind :configure]]
    (let [effects (atom 0)
          source (cond-> {:fns [{:name :late key {}}]}
                   explicit-version? (assoc :input-format 1))]
      (binding [*on-effect* #(swap! effects inc)]
        (with-sources {"packages/format-fixture-main/package.edn" (package-source ["early" "late"] [])
                       "packages/format-fixture-main/early/fns.edn" early-source
                       "packages/format-fixture-main/early/impls.clj" impl-source
                       "packages/format-fixture-main/late/fns.edn" (pr-str source)}
          (fn [_]
            (let [failure (input-format-error #(loader/load-packages ["format-fixture-main"]))]
              (is (= :mixed-input-format (:code failure)))
              (is (zero? @effects)))))))))


(deftest valid-pinned-module-publishes-the-authenticated-primitive-receipt
  (let [owner (ids/fn-id "format.fixture" :checked-echo)
        abi (ids/fn-id "format.fixture" :echo)
        source (pr-str {:input-format 2 :namespace "format.fixture"
                        :fns [{:name :checked-echo :input {:x :int} :return-type :int}]})
        admission {:module ["format-fixture-main" "checked"]
                   :fn-id owner :abi-fn-id abi :sha256 (ids/digest-hex "SHA-256" source)}
        impl (fn [args _ctx] (:x args))]
    (with-sources {"packages/format-fixture-main/package.edn" (package-source ["early" "checked"] [])
                   "packages/format-fixture-main/early/fns.edn" early-source
                   "packages/format-fixture-main/checked/fns.edn" source}
      (fn [_]
        (with-redefs-fn {#'loader/load-module-impls (fn [_ module]
                                                      (case module "early" {:echo impl} "checked" {:checked-echo impl}))}
          #(let [definitions (:base-fn-defs (loader/load-packages ["format-fixture-main"] {:primitive-input admission}))
                 receipt (:checked-echo (primitive/declarations definitions))
                 forged (with-meta (:checked-echo definitions) {::primitive/source (Object.)})]
             (is (= owner (get-in receipt [:parsed :fn-id])))
             (is (= abi (:abi-fn-id receipt)))
             (is (= :package-error/primitive-admission
                    (:type (input-format-error (fn [] (primitive/declarations {:checked-echo forged}))))))))))))


(deftest unsupported-record-member-default-stops-before-loading-implementations
  (let [member {:type [:union :null :text] :required false :default false}
        record-type {:id :text :label [:union :null :text]}
        witness (pr-str {:namespace "format.fixture" :fns [{:name :echo :args {:x {:type record-type}} :return-type :text}]})
        source (pr-str {:input-format 2 :namespace "format.fixture"
                        :fns [{:name :checked-echo :input {:x {:type {:id :text :label member} :required true}}
                               :return-type :text}]})
        admission {:module ["format-fixture-main" "checked"]
                   :fn-id (ids/fn-id "format.fixture" :checked-echo)
                   :abi-fn-id (ids/fn-id "format.fixture" :echo)
                   :record-contract {:x record-type}
                   :sha256 (ids/digest-hex "SHA-256" source)}
        loaded-impls (atom 0)]
    (binding [*on-effect* #(swap! loaded-impls inc)]
      (with-sources {"packages/format-fixture-main/package.edn" (package-source ["early" "checked"] [])
                     "packages/format-fixture-main/early/fns.edn" witness
                     "packages/format-fixture-main/early/impls.clj" impl-source
                     "packages/format-fixture-main/checked/fns.edn" source}
        (fn [_]
          (let [failure (input-format-error #(loader/load-packages ["format-fixture-main"] {:primitive-input admission}))]
            (is (= :staged-record-member-default-unsupported (:code failure)))
            (is (zero? @loaded-impls))
            (is (empty? (loaded/read-roster)))))))))


(deftest pins-preflight-all-modules-before-loading-implementations
  (let [root "format.fixture"
        abi (ids/fn-id root :echo)
        make-source (fn [name]
                      (pr-str {:input-format 2 :namespace root
                               :fns [{:name name :input {:x :int} :return-type :int}]}))
        make-pin (fn [module name source]
                   {:module ["format-fixture-main" module] :fn-id (ids/fn-id root name)
                    :abi-fn-id abi :sha256 (ids/digest-hex "SHA-256" source)})
        a (make-source :checked-a)
        b (make-source :checked-b)
        left (make-pin "left" :checked-a a)
        right (make-pin "right" :checked-b b)
        impl (fn [args _ctx] (:x args))
        effects (atom 0)]
    (with-sources {"packages/format-fixture-main/package.edn" (package-source ["early" "left" "right"] [])
                   "packages/format-fixture-main/early/fns.edn" early-source
                   "packages/format-fixture-main/left/fns.edn" a
                   "packages/format-fixture-main/right/fns.edn" b}
      (fn [_]
        (with-redefs-fn {#'loader/load-module-impls
                         (fn [_ module]
                           (swap! effects inc)
                           {(case module "early" :echo "left" :checked-a "right" :checked-b) impl})}
          (fn []
            (let [load! #(loader/load-packages ["format-fixture-main"] %)
                  result (load! {:primitive-inputs [left right]})]
              (is (= #{:checked-a :checked-b} (set (keys (primitive/declarations (:base-fn-defs result))))))
              (is (= 3 @effects))
              (reset! effects 0)
              (doseq [[options expected]
                      [[{:primitive-inputs [left left]} :package-error/primitive-admission]
                       [{:primitive-input left :primitive-inputs [right]} :package-error/primitive-admission]
                       [{:primitive-inputs [left right (assoc right :module ["format-fixture-main" "missing"])]}
                        :package-error/primitive-admission]
                       [{:primitive-inputs [left (assoc right :sha256 "wrong")]} :input/staged-module]]]
                (is (= expected (:type (input-format-error #(load! options)))))
                (is (zero? @effects))))))))))


(deftest native-input-fields-preserve-absence-and-explicit-defaults
  (let [effects (atom 0)
        definition {:name :echo :return-type :int :input {:x :int}}
        load! (fn [fields]
                (with-sources {"packages/format-fixture-main/package.edn" (package-source ["early"] [])
                               "packages/format-fixture-main/early/impls.clj" impl-source
                               "packages/format-fixture-main/early/fns.edn"
                               (pr-str {:input-format 2 :namespace "format.fixture" :fns fields})}
                  (fn [_] (get-in (loader/load-packages ["format-fixture-main"]) [:base-fn-defs :echo]))))]
    (binding [*on-effect* #(swap! effects inc)]
      (doseq [invalid [[(assoc definition :args {})]
                       [(assoc definition :parent :other)]
                       [(assoc definition :bind {})]
                       [(assoc-in definition [:input :x] {:type :int :default 1})]
                       [(assoc-in definition [:input :x] {:type :int :value 1})]
                       [definition definition]]]
        (is (= :unsupported-input-format (:code (input-format-error #(load! invalid))))))
      (is (zero? @effects))
      (let [echo (load! [definition])]
        (is (= {:x {:type :int :required true}} (:args echo)))
        (is (= 7 ((:impl echo) {:x 7} nil))))
      (let [field {:type :any :required true :default {}}
            echo (load! [(assoc-in definition [:input :x] field)])]
        (is (= {:type :any :required true :value {}} (get-in echo [:args :x]))))
      (doseq [default [nil false []]]
        (let [field {:type :any :required false :default default}
              echo (load! [(assoc-in definition [:input :x] field)])]
          (is (= {:type :any :required false :value default} (get-in echo [:args :x]))))))))


(deftest pinned-closure-precedes-implementation-effects
  (let [effects (atom 0)
        path "resources/packages/format-fixture-main/nested/early/fns.edn"
        text (pr-str {:input-format 2 :namespace "format.fixture"
                      :fns [{:name :echo :input {:x :int} :return-type :int}]})
        files {path (String/.getBytes text java.nio.charset.StandardCharsets/UTF_8)}
        graph {:fns {} :fields {} :members {} :bindings {}}
        entry {:path path :admission {:sha256 (ids/digest-hex "SHA-256" text) :generated-ids []}}
        {:keys [payload sha256]} (layout/pack graph {} [entry])
        run #(loader/load-structured-packages ["format-fixture-main"] payload sha256 %)
        fixtures {"packages/format-fixture-main/package.edn" (package-source ["nested/early"] [])
                  "packages/format-fixture-main/nested/early/impls.clj" impl-source
                  "packages/format-fixture-main/nested/early/fns.edn" "untrusted"}]
    (binding [*on-effect* #(swap! effects inc)]
      (with-sources (assoc fixtures "packages/format-fixture-main/package.edn" (package-source ["nested/early" "late"] []))
        (fn [_]
          (is (= :package-error/structured-modules (:type (input-format-error #(run files)))))
          (is (zero? @effects))))
      (with-sources fixtures
        (fn [{:keys [reads]}]
          (is (some? (input-format-error #(run {path (byte-array 1)}))))
          (is (zero? @effects))
          (let [packages (run files)]
            (is (= 1 @effects))
            (is (= {:x {:type :int :required true}} (get-in packages [:base-fn-defs :echo :args])))
            (is (= graph (select-keys (:structured-graph packages) (keys graph))))
            (is (not-any? #(str/ends-with? % "/fns.edn") @reads))))))))


(deftest pinned-lesson-and-compiled-package-have-disjoint-ownership
  (let [text (fn [label]
               (pr-str {:input-format 2 :namespace "format.fixture"
                        :fns [{:name label :input {:x :int} :return-type :int}]}))
        original (text :echo)
        lesson (text :checked-echo)
        path "resources/packages/format-fixture-main/early/fns.edn"
        files {path (String/.getBytes original java.nio.charset.StandardCharsets/UTF_8)}
        graph {:fns {} :fields {} :members {} :bindings {}}
        entry {:path path :admission {:sha256 (ids/digest-hex "SHA-256" original) :generated-ids []}}
        {:keys [payload sha256]} (layout/pack graph {} [entry])
        admission {:module ["format-fixture-main" "checked"]
                   :fn-id (ids/fn-id "format.fixture" :checked-echo)
                   :abi-fn-id (ids/fn-id "format.fixture" :echo)
                   :sha256 (ids/digest-hex "SHA-256" lesson)}
        effects (atom [])
        impl (fn [args _ctx] (:x args))
        run (fn [pins] (loader/load-structured-packages ["format-fixture-main"] payload sha256 files {:primitive-inputs pins}))]
    (with-sources {"packages/format-fixture-main/package.edn" (package-source ["early" "checked"] [])
                   "packages/format-fixture-main/checked/fns.edn" lesson}
      (fn [_]
        (with-redefs-fn {#'loader/load-module-impls (fn [_ module]
                                                      (swap! effects conj module)
                                                      (case module "early" {:echo impl} "checked" {:checked-echo impl}))}
          (fn []
            (doseq [pins [[] [(assoc admission :sha256 "wrong")]
                          [(assoc admission :module ["format-fixture-main" "early"])]]]
              (is (thrown? clojure.lang.ExceptionInfo (run pins))))
            (is (empty? @effects))
            (is (= #{:checked-echo} (set (keys (primitive/declarations (:base-fn-defs (run [admission])))))))
            (is (= ["early" "checked"] @effects))))))))


(deftest standalone-native-modules-require-local-abi-admissions
  (let [package "format-fixture-native"
        pin {:abi-fn-id (ids/fn-id "format.fixture" :echo)}
        declaration {:name :echo :input {:x :int} :return-type :int}
        source {:input-format 2 :namespace "format.fixture" :fns [declaration]}
        read-native (fn [value pins]
                      (with-sources
                        {"packages/format-fixture-native/native/fns.edn" (pr-str value)
                         "packages/format-fixture-native/native/impls.clj" ""}
                        (fn [_] (#'loader/admitted-native-source package "native" pins))))
        pins {[package "primitive"] pin}]
    (is (= :echo (get-in (read-native source pins) [:fns 0 :name])))
    (doseq [[value admissions] [[source {["format-fixture-other" "primitive"] pin}]
                                [(dissoc source :input-format) pins]
                                [(update source :fns conj (assoc declaration :name :unapproved)) pins]]]
      (is (= :package-error/structured-modules
             (:type (input-format-error #(read-native value admissions))))))))
