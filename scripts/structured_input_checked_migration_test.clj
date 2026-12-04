(ns ^:serial structured-input-checked-migration-test
  (:require
    [babashka.fs :as fs]
    [babashka.process :as process]
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.test :refer [deftest is]]
    [graphden.executor.runtime :as rt]
    [graphden.input.compile :as compiled]
    [graphden.input.context :as context]
    [graphden.input.package-execution :as execution]
    [graphden.input.source-certification :as certification]
    [graphden.input.source-snapshot :as snapshot]
    [graphden.packages.loader :as loader]
    [graphden.packages.records.ids :as ids]
    [structured-input-migrate :as migrate]))


(defn- write-source!
  [root]
  (let [directory (fs/path root "resources/packages/query")
        modules [["core/refinements" #{:keyword-map}] ["core/collections" #{:get :first}]
                 ["core/logic" #{:coalesce}] ["storage/pg" #{:pg-query}]
                 ["app/feedback" #{:_fb-count-row :_fb-count-n :_fb-recent-total}]]]
    (doseq [[path names] modules]
      (let [source (edn/read-string (slurp (io/resource (str "packages/" path "/fns.edn"))))
            module (fs/path directory path)]
        (fs/create-dirs module)
        (spit (str (fs/path module "fns.edn"))
              (pr-str (update source :fns #(filterv (comp names :name) %))))))
    (spit (str (fs/path directory "package.edn")) (pr-str {:name "query" :dependencies [] :modules (mapv first modules)}))
    (doseq [args [["init" "--quiet"] ["add" "."]
                  ["-c" "user.name=Migration" "-c" "user.email=migration@example.invalid" "-c" "commit.gpgsign=false" "commit" "--quiet" "-m" "fixture"]]]
      (process/check @(process/process (into ["git"] args) {:dir (str root) :out :string :err :string})))))


(defn- invoke-query
  [package roots owner repository output]
  (let [path "resources/packages/query/app/feedback/fns.edn"
        artifact (edn/read-string (slurp (str (fs/path output "artifact.edn"))))
        module (first (filter #(= path (:path %)) (:modules artifact)))
        payload (java.nio.file.Files/readAllBytes (fs/path output "staging" "fixture" path))
        calls (atom [])
        natives (select-keys (:base-fn-defs (loader/load-packages ["core"])) [:coalesce :get :first])
        impls (into {(ids/fn-id "storage.pg" :pg-query)
                     (fn [args _] (rt/resolve-arg args :hsql) (swap! calls conj :query) [{:n 55}])}
                    (map (fn [[n f]] [(ids/fn-id (:namespace f) n) (:impl f)])) natives)
        trusted (into {} (map (fn [[id f]] [id {:signature (get roots id) :impl f}])) impls)
        tables (select-keys (:context (snapshot/freeze-invocation package owner roots)) [:fns :fields :members :bindings])
        runs [(execution/compile-package package owner roots impls)
              (execution/compile-staged-module package owner roots impls
                                               {:legacy-module (edn/read-string (slurp (str (fs/path repository path))))
                                                :bytes payload :sha256 (get-in module [:patch :target-sha256])
                                                :visible-fn-ids (set (keys (:declarations package)))})
              (compiled/compile-stored (context/build-context tables) owner trusted)]]
    (doseq [p runs]
      (reset! calls [])
      (is (= :checked (get-in p [:analysis :status])))
      (is (= 55 ((:invoke p) {} {})))
      (is (= [:query] @calls)))))


(defn- checked-command
  [repository output owner]
  (let [verify certification/verify-plan
        observed (atom nil)
        options (migrate/cli-options ["--trusted-package" "storage" "--repo" "fixture" (str repository) "--output" (str output)])
        outcome (with-redefs [certification/verify-plan
                              (fn [prepared definitions input roots]
                                (let [result (verify prepared definitions input roots)]
                                  (when (some #(= owner (:identity %)) (get-in result [:plan :definitions]))
                                    (reset! observed {:package (:package result) :roots roots :graph (:legacy-graph input)}))
                                  result))]
                  (migrate/migrate! options))
        report (edn/read-string (slurp (str (fs/path output "report.edn"))))
        target (first (for [p (get-in report [:report :packages]) d (:definitions p) :when (= owner (:identity d))] d))]
    (assoc @observed :target target :outcome outcome)))


(defn- change-external-query-type!
  [repository]
  (let [directory (fs/path repository "resources/packages/query")
        type-file (str (fs/path directory "core/refinements/fns.edn"))
        query-file (str (fs/path directory "storage/pg/fns.edn"))
        source (edn/read-string (slurp type-file))
        original (first (:fns source))]
    (spit type-file (pr-str (update source :fns conj (assoc original :name :external-query-map))))
    (spit query-file (pr-str (assoc-in (edn/read-string (slurp query-file)) [:fns 0 :args :hsql :type] :external-query-map)))))


(deftest checked-command-certifies-the-original-query-operand
  (fs/with-temp-dir [dir {:prefix "graphden-checked-input-"}]
                    (let [repository (fs/path dir "query")
                          output (fs/path dir "result")
                          owner (ids/fn-id "app.feedback" :_fb-recent-total)
                          pg (ids/fn-id "storage.pg" :pg-query)
                          hsql (ids/slot-id pg :hsql)]
                      (write-source! repository)
                      (let [{:keys [outcome target package roots graph]} (checked-command repository output owner)
                            abi (get-in roots [pg :physical-abi :arguments :hsql])]
                        (is (= ["app.feedback" :_fb-recent-total] (:definition target)))
                        (is (= :supported (:status target)) (pr-str (select-keys target [:scope-certification :blockers])))
                        (is (= [:complete 0 1] ((juxt :status :exit-code :staged-repositories) outcome)) (pr-str outcome))
                        (is (= [hsql (get-in graph [:slot-map hsql :type-fn-id])] ((juxt :field-id :type-id) abi)))
                        (when (= :complete (:status outcome))
                          (invoke-query package roots owner repository output))
                        (change-external-query-type! repository)
                        (let [changed (checked-command repository (fs/path dir "changed") owner)]
                          (is (= abi (get-in changed [:roots pg :physical-abi :arguments :hsql])))
                          (is (not= (:type-id abi) (get-in changed [:graph :slot-map hsql :type-fn-id])))
                          (is (= [:blocked 1 0] ((juxt :status :exit-code :staged-repositories) (:outcome changed))))
                          (is (= [owner :blocked] ((juxt :identity :status) (:target changed)))))))))
