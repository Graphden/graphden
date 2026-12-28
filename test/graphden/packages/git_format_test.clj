(ns graphden.packages.git-format-test
  "The git-facing text layout (`packages.git-format`): byte-determinism,
   the module-file shape, and the text-level fixpoint over the full
   package corpus — `files->bundle ∘ bundle->files` must be
   parse-identical to the bundle it started from."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.packages.git-format :as gf]
    [graphden.packages.loader :as loader]))


(def ^:private fixture
  [{:name :alpha :namespace "acme.demo" :parent :add :bind {:nums [:value [1 2]]}}
   {:name :beta :namespace "acme.demo" :parent :alpha
    :bind {:nums [:value [1 2 3]]} :description "extends alpha"}
   {:name :gamma :namespace "acme.other" :parent :const :bind {:value [:value "s"]}}
   {:name :rooty :parent :const :bind {:value [:value 42]}}])


(deftest lays-out-one-module-file-per-namespace-plus-manifest
  (let [files (gf/bundle->files fixture {:branch "main"})]
    (testing "file set: one per namespace, root defs in _root, manifest"
      (is (= #{"fns/acme.demo.edn" "fns/acme.other.edn" "fns/_root.edn" "graphden.edn"}
             (set (keys files)))))
    (testing "a module file is the fns.edn module shape"
      (let [demo (get files "fns/acme.demo.edn")]
        (is (str/includes? demo "{:namespace \"acme.demo\""))
        (is (str/includes? demo ":name :alpha"))
        (is (not (str/includes? demo ":namespace \"acme.demo\"\n :fns\n [{:name :alpha\n   :namespace"))
            "per-def :namespace is folded into the module header")))
    (testing "defs inside a file sort by name"
      (let [demo (get files "fns/acme.demo.edn")]
        (is (< (str/index-of demo ":name :alpha")
               (str/index-of demo ":name :beta")))))
    (testing "the manifest records format, files and the caller's meta"
      (let [manifest (get files "graphden.edn")]
        (is (str/includes? manifest (str ":format " gf/format-version)))
        (is (str/includes? manifest ":branch \"main\""))))))


(deftest round-trips-the-fixture-exactly
  (let [files (gf/bundle->files fixture)
        back (gf/files->bundle files)]
    (is (= (set fixture) (set back))
        "files->bundle returns the same defs (order may differ — set compare)")))


(deftest output-is-byte-deterministic
  (testing "same input twice → identical bytes"
    (is (= (gf/bundle->files fixture) (gf/bundle->files fixture))))
  (testing "shuffled input order → identical bytes (layout sorts)"
    (is (= (gf/bundle->files fixture)
           (gf/bundle->files (vec (reverse fixture)))))))


(deftest refuses-a-newer-format-and-a-moved-module
  (testing "a manifest from the future is refused, not misread"
    (is (thrown-with-msg? Exception #"newer format"
          (gf/files->bundle {"graphden.edn" (str "{:format " (inc gf/format-version) "}")}))))
  (testing "a module file whose :namespace disagrees with its path is refused"
    (is (thrown-with-msg? Exception #"does not match its file"
          (gf/files->bundle
            {"fns/acme.demo.edn" "{:namespace \"acme.moved\" :fns []}"})))))


(deftest corpus-text-fixpoint
  (let [packages (loader/read-declarations ["core" "web" "app" "registry" "mcp"])
        bundle (into (:fn-defs packages) (vals (:base-fn-defs packages)))
        files (gf/bundle->files bundle)
        back (gf/files->bundle files)]
    (testing "nothing gained or lost through the text layout"
      (is (= (count bundle) (count back)))
      (is (= (set bundle) (set back))
          "the text layout is lossless at the def level"))
    (testing "byte stability on the full corpus"
      (is (= files (gf/bundle->files bundle))))))
