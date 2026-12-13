(ns graphden.input.http-boot-test
  (:require
    [clojure.test :refer [deftest is]]
    [graphden.executor.registry.core :as registry]
    [graphden.input.http-boot :as boot]))


(deftest prepared-ring-handler-uses-the-listeners-registry-on-a-worker
  (let [listener-rich (atom {})
        listener-organizations (atom {})
        branch-rich (atom {})
        branch-organizations (atom {})
        id (random-uuid)
        handler (with-meta
                  (fn [request]
                    [request (registry/active-rich-types-atom) (registry/active-per-org-rich-atom)])
                  {:graphden.executor/fn-id id})
        ring (#'boot/ring-with-type-registry handler listener-rich listener-organizations)
        request {:uri "/api/types/candidates"}]
    (is (= {:graphden.executor/fn-id id} (meta ring)))
    (binding [registry/*rich-types-override* nil
              registry/*per-org-rich-override* nil]
      (is (= [request listener-rich listener-organizations] (ring request))))
    (binding [registry/*rich-types-override* branch-rich
              registry/*per-org-rich-override* branch-organizations]
      (is (= [request branch-rich branch-organizations] (ring request))))))
