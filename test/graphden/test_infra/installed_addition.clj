(ns graphden.test-infra.installed-addition
  "Exercise independently admitted modules on a clone of the installed stock graph."
  (:require
    [clojure.java.io :as io]
    [graphden.packages.loader :as loader]
    [graphden.packages.owned :as owned]
    [graphden.packages.structured-lessons :as lessons]
    [graphden.test-infra.golden-app :as golden]
    [graphden.test-infra.installed-stock :as installed]))


(defn load-pinned
  [package pin]
  (let [{:keys [directory sha256]} (installed/release ["core"])
        packages (loader/load-structured-directory ["core" package]
                                                   {:structured-directory (str (io/file directory "modules"))
                                                    :structured-sha256 sha256}
                                                   {:primitive-input pin})]
    (#'lessons/addition packages #{package} [pin])))


(defn context
  [addition]
  (let [keys-to-merge [::owned/native-signatures ::owned/list-implementations ::owned/primitive-input-types]]
    (update (:ctx golden/*bootstrap*) :base-fns
            (fn [installed]
              (vary-meta (merge installed addition) #(merge-with merge % (select-keys (meta addition) keys-to-merge)))))))
