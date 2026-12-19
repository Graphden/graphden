(ns ^:serial graphden.packages.app.feedback-routes-test
  "`^:serial` — the arm-gate is a read of the process-global
   deploy-config atom, which the seam-installing namespaces mutate.

   Regression sentinels for the feedback intake (`app.feedback`).

   POST /api/feedback is an OPEN write route — the abuse posture lives
   in the composition, so these tests pin it structurally: the env
   arm-gate guards the ladder, the honeypot precedes validation, every
   stored field is clipped, the response carries the CORS header the
   cross-origin form depends on, and both routes stay on the OPEN
   templates (flipping them to auth-required would silently break
   reporting from other instances' editors).

   Also pins the baked-twin invariant: the default intake URL exists in
   two places by design (the server-side :_fb-config-url default and
   editor-feedback.js's dead-backend fallback) — they must never drift."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [graphden.test-infra.native-packages :as native-packages]))


(def ^:private feedback (delay (native-packages/module-source "app" "feedback")))


(def ^:private defs
  (delay (into {} (map (juxt :name identity))
               (concat (:fns @feedback) (:fns (native-packages/module-source "app" "routes"))))))


(defn- private-reader
  [[op target]]
  (when (and (= :ref op) (= (:namespace @feedback) (namespace target)))
    (some #(when (= (:name %) (keyword (name target))) %) (:private-fns @feedback))))


(defn- literal
  [[op v]]
  (when (= :value op) v))


(defn- items
  [definition field]
  (let [[op builder] (get-in definition [:bind field])]
    (when (and (= :list-builder op) (= :append-only (:tail builder)))
      (:items builder))))


(deftest feedback-routes-stay-open
  (testing "the intake POST is an open route (reporting must not need an account here)"
    (is (= :post-route (:parent (get @defs :api-feedback)))))
  (testing "the config probe is an open route (anonymous/demo sessions load the form)"
    (is (= :get-route (:parent (get @defs :api-feedback-config))))))


(deftest intake-response-carries-cors
  (let [fd (get @defs :_fb-cors-json-content-type)
        headers (if (:bind fd) (literal (get-in fd [:bind [:map :headers]])) (get-in fd [:args :headers]))]
    (testing "the form posts cross-origin — without ACAO the browser refuses the response"
      (is (= "*" (get headers "Access-Control-Allow-Origin")))
      (is (str/starts-with? (str (get headers "Content-Type")) "application/json")))
    (testing "the handler actually wears that content-type axis"
      (is (some #{:_fb-cors-json-content-type} (:parents (get @defs :feedback-handler)))))))


(deftest intake-decision-ladder-posture
  (let [result (get @defs :_fb-result)]
    (if (:bind result)
      (let [[guard disabled honeypot accepted] (items result :clauses)
            check (private-reader guard)]
        (is (= :core.logic/not (:parent check)))
        (is (= [:ref :app.feedback/_fb-intake-enabled?] (get-in check [:bind :value])))
        (is (= {:ok false :error "disabled"} (literal disabled)))
        (is (= [:ref :app.feedback/_fb-honeypot?] honeypot))
        (is (= {:ok true} (literal accepted))))
      (let [clauses (get-in result [:args :clauses])]
        (is (= :_fb-intake-enabled? (get-in (first clauses) [:args :value])))
        (is (= "disabled" (get-in (second clauses) [:value :error])))
        (is (= :_fb-honeypot? (nth clauses 2)))
        (is (= {:ok true} (:value (nth clauses 3))))))))


(deftest stored-fields-are-clipped
  (testing "every stored field rides :str-clip with its cap"
    (doseq [[n cap] [[:_fb-text 10000] [:_fb-email 200] [:_fb-context-json 32768]]]
      (let [fd (@defs n)]
        (is (= cap (if (:bind fd) (literal (get-in fd [:bind :limit])) (get-in fd [:args :limit]))))
        (is (= :str-clip (:parent fd)) (str n " must be clipped"))))))


(deftest rate-caps-present
  (let [fd (@defs :_fb-rate-limited?)]
    (if (:bind fd)
      (let [checks (mapv private-reader (items fd :values))]
        (is (= [:core.arithmetic/gte :core.arithmetic/gte] (mapv :parent checks)))
        (is (= #{[[:ref :app.feedback/_fb-recent-total] [:value 200]]
                 [[:ref :app.feedback/_fb-recent-by-ip] [:value 20]]}
               (set (map #(items % :nums) checks)))))
      (is (= #{200 20} (set (map #(get-in % [:args :nums 1 :value]) (get-in fd [:args :values]))))))))


(deftest default-intake-url-baked-twins-agree
  (let [fd (@defs :_fb-config-url)
        server-default (if (:bind fd) (literal (second (items fd :clauses))) (get-in fd [:args :clauses 1 :value]))
        js (slurp (io/resource "packages/app/editor/editor-feedback.js"))
        [_ js-default] (re-find #"FEEDBACK_DEFAULT_URL = '([^']+)'" js)]
    (testing "server config default == the JS dead-backend fallback"
      (is (string? server-default))
      (is (= server-default js-default)))))
