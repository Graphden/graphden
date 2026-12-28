(ns graphden.test-infra.linked-contract
  "Share the checked public contracts and dependency edges across package tests."
  (:require
    [clojure.java.io :as io]
    [graphden.executor.registry.core :as registry]
    [graphden.packages.loader :as loader]
    [graphden.packages.structured-layout :as layout]
    [graphden.packages.structured-types :as structured-types]
    [graphden.test-infra.installed-stock :as installed]
    [graphden.test-infra.native-packages :as native]))


(defn- read-contracts
  []
  (let [packages ["core" "storage" "web" "app-base" "app" "registry" "mcp" "examples" "mathx"]
        {:keys [directory sha256]} (installed/require-release packages)
        {:keys [payload files]} (layout/read-directory (io/file directory "modules"))
        {:keys [signatures graph] :as linked} (layout/load-sources payload sha256 files)
        {:keys [fns bindings]} graph
        definitions (:base-fn-defs (native/load-native packages))]
    (loader/verify-linked-declarations! linked)
    {:by-name (group-by :name (map (fn [[id signature]] (assoc signature :id id)) (structured-types/linked-signatures graph signatures definitions)))
     :native definitions
     :names (update-vals fns #(keyword (:name %)))
     :edges (reduce (fn [edges {:keys [fn-id ref-fn-id]}]
                      (if ref-fn-id (update edges fn-id conj ref-fn-id) edges))
                    (update-vals fns #(set (:parent-ids %)))
                    (vals bindings))}))


(def ^:private contracts (delay (read-contracts)))


(defn signature
  [n]
  (let [{:keys [by-name native]} @contracts
        [entry & more] (by-name n)]
    (cond
      (seq more) (throw (ex-info "Ambiguous linked contract" {:name n}))
      entry entry
      (native n) (let [{:keys [args return-type effects]} (native n)]
                   {:input-types (update-vals args :type) :return return-type :effects effects})
      :else (throw (ex-info "Missing linked contract" {:name n})))))


(defn closure-names
  [roots]
  (let [{:keys [names edges]} @contracts]
    (loop [pending (into [] (keep #(:id (signature %))) roots) seen #{}]
      (if-let [id (peek pending)]
        (recur (if (seen id) (pop pending) (into (pop pending) (edges id))) (conj seen id))
        (into #{} (map names) seen)))))


(defn matching-names
  [pattern]
  (filter #(re-find pattern (name %)) (keys (:by-name @contracts))))


(defn register!
  "Give synthetic checker callers the same signature as package startup."
  [n]
  (let [{:keys [id input-types] :as entry} (signature n)]
    (if id
      (registry/record-rich-types-raw!
        id n (assoc (dissoc entry :id :browser-input :input-types) :args input-types))
      (registry/record-rich-types! n (get-in @contracts [:native n])))))
