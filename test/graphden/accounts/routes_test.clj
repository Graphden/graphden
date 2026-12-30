(ns graphden.accounts.routes-test
  "Integration tests for the /auth/* Ring router against a real Postgres:
   password signup/login/logout with the gd_session cookie, the email-verify
   redirect, OAuth start (redirect + state cookie) and callback (state check +
   with-redefed exchange → session), the Telegram widget callback, and the
   Telegram link-intent gate (`/auth/telegram/start` nonce → callback links
   only on a match — the link-CSRF fix). Tagged `:integration`."
  (:require
    [cheshire.core :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [graphden.accounts.account-schema :as account-schema]
    [graphden.accounts.core :as core]
    [graphden.accounts.crypto :as crypto]
    [graphden.accounts.email :as email]
    [graphden.accounts.identity-schema :as identity-schema]
    [graphden.accounts.oauth :as oauth]
    [graphden.accounts.routes :as routes]
    [graphden.accounts.session-schema :as session-schema]
    [graphden.schema.malli.core :as mds]
    [graphden.schema.protocol.protocol :as ds]
    [graphden.storage.postgres.core :as pg]
    [graphden.storage.protocol.core :as sp]
    [graphden.test-infra.shared-container :as sc]))


(def ^:dynamic *container* nil)
(def ^:private storage-atom (atom nil))
(def ^:private origin "https://app.graphden.dev")


(defn- accounts-schema
  []
  (-> (mds/create-builder)
      (account-schema/extend-builder)
      (identity-schema/extend-builder)
      (session-schema/extend-builder)
      (ds/build)))


(defn- with-schema
  [f]
  (let [s (pg/create-storage (sc/get-config))]
    (sp/initialize s (accounts-schema))
    (reset! storage-atom s)
    (f)))


(use-fixtures :once
  (sc/shared-container-fixture #'*container*)
  with-schema)


(defn- storage
  []
  @storage-atom)


(defn- set-cookie-token
  "Extract the gd_session value from a response's Set-Cookie, or nil."
  [resp]
  (some->> (get-in resp [:headers "Set-Cookie"])
           (re-find #"gd_session=([^;]+)")
           second
           not-empty))


(deftest ^:integration password-signup-login-logout-through-http
  (let [sink (atom [])
        router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer sink)
                                    :app-origin origin})]
    (testing "signup sets a working session cookie + fires a verification email"
      (let [resp (router {:request-method :post :uri "/auth/signup"
                          :body (json/generate-string {:email "rt-a@example.com" :password "pw-rt-a-123"})})
            token (set-cookie-token resp)]
        (is (= 200 (:status resp)))
        (is (str/includes? (get-in resp [:headers "Set-Cookie"]) "HttpOnly"))
        (is (str/includes? (get-in resp [:headers "Set-Cookie"]) "Secure"))
        (is (some? (core/authenticate-token (storage) token)) "cookie session authenticates")
        (is (= 1 (count @sink)) "a verification email was sent")))
    (testing "login returns a fresh session; wrong password 401s"
      (let [ok (router {:request-method :post :uri "/auth/login"
                        :body (json/generate-string {:email "rt-a@example.com" :password "pw-rt-a-123"})})]
        (is (= 200 (:status ok)))
        (is (some? (core/authenticate-token (storage) (set-cookie-token ok)))))
      (is (= 401 (:status (router {:request-method :post :uri "/auth/login"
                                   :body (json/generate-string {:email "rt-a@example.com" :password "nope"})})))))
    (testing "logout revokes the presented session and clears the cookie"
      (let [token (set-cookie-token (router {:request-method :post :uri "/auth/login"
                                             :body (json/generate-string {:email "rt-a@example.com" :password "pw-rt-a-123"})}))
            resp (router {:request-method :post :uri "/auth/logout"
                          :headers {"cookie" (str "gd_session=" token)}})]
        (is (= 200 (:status resp)))
        (is (str/includes? (get-in resp [:headers "Set-Cookie"]) "Max-Age=0"))
        (is (nil? (core/authenticate-token (storage) token)) "session revoked server-side")))
    (testing "logout-all kills every session of the account"
      (let [login #(set-cookie-token (router {:request-method :post :uri "/auth/login"
                                              :body (json/generate-string {:email "rt-a@example.com" :password "pw-rt-a-123"})}))
            t1 (login)
            t2 (login)]
        (is (= 200 (:status (router {:request-method :post :uri "/auth/logout-all"
                                     :headers {"cookie" (str "gd_session=" t1)}}))))
        (is (nil? (core/authenticate-token (storage) t1)))
        (is (nil? (core/authenticate-token (storage) t2)) "the OTHER session died too")
        (is (= 401 (:status (router {:request-method :post :uri "/auth/logout-all"})))
            "logout-all requires auth")))))


(deftest ^:integration verify-link-through-http
  (let [sink (atom [])
        router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer sink)
                                    :app-origin origin})]
    (router {:request-method :post :uri "/auth/signup"
             :body (json/generate-string {:email "rt-verify@example.com" :password "pw-rt-v-123"})})
    (let [link-token (-> (re-find #"/auth/verify\?token=([^\s\"]+)" (:text (first @sink))) second)
          resp (router {:request-method :get :uri "/auth/verify" :query-string (str "token=" link-token)})]
      (is (= 302 (:status resp)))
      (is (= "" (:body resp)))
      (is (= (str origin "/?verified=1") (get-in resp [:headers "Location"])))
      (is (= "rt-verify@example.com" (:primary-email (core/account-by-email (storage) "rt-verify@example.com")))))))


(deftest ^:integration oauth-start-and-callback
  (let [router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin
                                    :oauth-providers {"github" {:client-id "gh-cid" :client-secret "gh-sec"}}})]
    (testing "start 302s to the provider and plants a state cookie"
      (let [resp (router {:request-method :get :uri "/auth/github/start"})
            sc (get-in resp [:headers "Set-Cookie"])]
        (is (= 302 (:status resp)))
        (is (str/starts-with? (get-in resp [:headers "Location"]) "https://github.com/login/oauth/authorize?"))
        (is (str/includes? sc "gd_oauth="))))
    (testing "callback with a mismatched state is rejected"
      (let [resp (router {:request-method :get :uri "/auth/github/callback"
                          :query-string "code=abc&state=WRONG"
                          :headers {"cookie" "gd_oauth=RIGHT"}})]
        (is (= 302 (:status resp)))
        (is (str/includes? (get-in resp [:headers "Location"]) "error=oauth_state"))))
    (testing "callback with a good state exchanges → creates account → sets session"
      (with-redefs [oauth/exchange-code! (fn [_ _ _ _]
                                           {:provider "github" :subject "gh-777"
                                            :email "octo@example.com" :email-verified? true
                                            :display-name "Octo"})]
        (let [resp (router {:request-method :get :uri "/auth/github/callback"
                            :query-string "code=goodcode&state=S1"
                            :headers {"cookie" "gd_oauth=S1"}})
              token (set-cookie-token resp)]
          (is (= 302 (:status resp)))
          (is (= (str origin "/") (get-in resp [:headers "Location"])))
          (is (some? (core/authenticate-token (storage) token)))
          (let [ident (core/find-identity (storage) "github" "gh-777")]
            (is (= "octo@example.com" (:primary-email (core/account-of (storage) (:account-id ident))))
                "a verified GitHub email is promoted to primary-email")))))
    (testing "a disabled provider is rejected"
      (is (str/includes? (get-in (router {:request-method :get :uri "/auth/google/start"}) [:headers "Location"])
                         "error=provider_disabled")))))


(deftest ^:integration social-callback-refuses-a-password-accounts-email
  (let [router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin
                                    :oauth-providers {"github" {:client-id "c" :client-secret "s"}}})
        {:keys [account]} (core/password-signup! (storage) {:email "rt-pw@example.com"
                                                            :password "rt-pw-pass-1"})]
    (sp/update-entity (storage) :account (:id account) {:primary-email "rt-pw@example.com"})
    (with-redefs [oauth/exchange-code! (fn [_ _ _ _]
                                         {:provider "github" :subject "gh-rt-pw"
                                          :email "rt-pw@example.com" :email-verified? true})]
      (let [resp (router {:request-method :get :uri "/auth/github/callback"
                          :query-string "code=c&state=S" :headers {"cookie" "gd_oauth=S"}})]
        (is (= 302 (:status resp)))
        (is (= (str origin "/login?error=email_has_password&provider=github")
               (get-in resp [:headers "Location"])))
        (is (nil? (set-cookie-token resp)) "no session minted")))))


(deftest ^:integration social-login-enforces-totp-when-enabled
  ;; A social identity ALONE must not mint a full session for an account that
  ;; enabled TOTP — the second factor would otherwise protect only the password
  ;; path. The social callback must route through the same pending-2fa step.
  (let [router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin
                                    :oauth-providers {"github" {:client-id "c" :client-secret "s"}}})]
    (with-redefs [oauth/exchange-code! (fn [_ _ _ _]
                                         {:provider "github" :subject "gh-2fa"
                                          :email "twofa@example.com" :email-verified? true
                                          :display-name "TwoFA"})]
      (let [cb #(router {:request-method :get :uri "/auth/github/callback"
                         :query-string "code=c&state=S" :headers {"cookie" "gd_oauth=S"}})
            r1 (cb)]
        (testing "first social login (no 2FA yet) mints a normal session"
          (is (some? (set-cookie-token r1))))
        ;; enable TOTP on the just-created account
        (let [acct-id (:account-id (core/find-identity (storage) "github" "gh-2fa"))
              acct (core/account-of (storage) acct-id)]
          (sp/update-entity (storage) :account (:id acct)
                            (assoc acct :totp-enabled? true :totp-secret "JBSWY3DPEHPK3PXP")))
        (let [r2 (cb)
              sc (str (get-in r2 [:headers "Set-Cookie"]))]
          (testing "with 2FA enabled the same social callback does NOT mint a session"
            (is (nil? (set-cookie-token r2)) "no gd_session cookie")
            (is (str/includes? sc "gd_2fa=") "a pending-2fa cookie is set instead")
            (is (str/includes? (get-in r2 [:headers "Location"]) "/login?totp=1")
                "redirects to the TOTP-entry state")))))))


(deftest ^:integration telegram-callback
  (let [bot "123:TG-BOTTOKEN"
        router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin :telegram {:bot-token bot}})
        auth-date (str (quot (System/currentTimeMillis) 1000))
        base {"id" "55" "first_name" "Tess" "username" "tess" "auth_date" auth-date}
        check (->> base (sort-by key) (map (fn [[k v]] (str k "=" v))) (str/join "\n"))
        h (crypto/hmac-sha256-hex (crypto/sha256-bytes bot) check)
        qs (str/join "&" (map (fn [[k v]] (str k "=" v)) (assoc base "hash" h)))]
    (testing "a valid widget payload logs in / creates the telegram account"
      (let [resp (router {:request-method :get :uri "/auth/telegram/callback" :query-string qs})
            token (set-cookie-token resp)]
        (is (= 302 (:status resp)))
        (is (some? (core/authenticate-token (storage) token)))
        (is (some? (core/find-identity (storage) "telegram" "55")))))
    (testing "a tampered payload is rejected"
      (let [bad (str/replace qs #"first_name=Tess" "first_name=Eve")
            resp (router {:request-method :get :uri "/auth/telegram/callback" :query-string bad})]
        (is (str/includes? (get-in resp [:headers "Location"]) "error=telegram"))))))


(deftest ^:integration telegram-link-requires-intent
  ;; The link-CSRF fix: a Telegram callback carrying the victim's (SameSite=Lax)
  ;; gd_session must NOT silently attach the presented identity — linking needs
  ;; the per-request gd_link_intent nonce that /auth/telegram/start plants,
  ;; mirroring the OAuth state check. Without it: no link, no session swap.
  (let [bot "123:TG-LINKTOKEN"
        router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin :telegram {:bot-token bot}})
        session (set-cookie-token (router {:request-method :post :uri "/auth/signup"
                                           :body (json/generate-string {:email "tg-link@example.com"
                                                                        :password "pw-tg-link-123"})}))
        acct-id (str (:id (core/authenticate-token (storage) session)))
        auth-date (str (quot (System/currentTimeMillis) 1000))
        base {"id" "909" "first_name" "Nine" "username" "nine" "auth_date" auth-date}
        check (->> base (sort-by key) (map (fn [[k v]] (str k "=" v))) (str/join "\n"))
        h (crypto/hmac-sha256-hex (crypto/sha256-bytes bot) check)
        payload-qs (str/join "&" (map (fn [[k v]] (str k "=" v)) (assoc base "hash" h)))]
    (testing "signed-in callback WITHOUT a gd_link_intent nonce refuses to link"
      (let [resp (router {:request-method :get :uri "/auth/telegram/callback"
                          :query-string payload-qs
                          :headers {"cookie" (str "gd_session=" session)}})]
        (is (= 302 (:status resp)))
        (is (str/includes? (get-in resp [:headers "Location"]) "error=link_intent"))
        (is (nil? (core/find-identity (storage) "telegram" "909"))
            "no telegram identity attached without proof of intent (no takeover)")
        (is (nil? (set-cookie-token resp)) "the victim's session is not swapped")))
    (testing "a mismatched state (attacker-guessed nonce) still refuses to link"
      (let [resp (router {:request-method :get :uri "/auth/telegram/callback"
                          :query-string (str payload-qs "&state=WRONG")
                          :headers {"cookie" (str "gd_session=" session "; gd_link_intent=RIGHT")}})]
        (is (str/includes? (get-in resp [:headers "Location"]) "error=link_intent"))
        (is (nil? (core/find-identity (storage) "telegram" "909")))))
    (testing "signed-in callback WITH a matching gd_link_intent nonce links"
      (let [start (router {:request-method :get :uri "/auth/telegram/start"})
            sc (get-in start [:headers "Set-Cookie"])
            state (second (re-find #"gd_link_intent=([^;]+)" sc))]
        (is (= 200 (:status start)))
        (is (str/includes? sc "HttpOnly") "the intent cookie is HttpOnly")
        (is (= state (:state (json/parse-string (:body start) true)))
            "start hands back the same nonce it planted")
        (let [resp (router {:request-method :get :uri "/auth/telegram/callback"
                            :query-string (str payload-qs "&state=" state)
                            :headers {"cookie" (str "gd_session=" session "; gd_link_intent=" state)}})]
          (is (= 302 (:status resp)))
          (is (str/includes? (get-in resp [:headers "Location"]) "/settings?linked=telegram"))
          (is (= acct-id (:account-id (core/find-identity (storage) "telegram" "909")))
              "telegram attached to the signed-in account only after intent"))))))


(deftest ^:integration linking-identities-through-http
  (let [router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin
                                    :oauth-providers {"github" {:client-id "c" :client-secret "s"}}})
        session (set-cookie-token (router {:request-method :post :uri "/auth/signup"
                                           :body (json/generate-string {:email "linkb@example.com" :password "pw-linkb-123"})}))]
    (testing "a signed-in user's OAuth callback LINKS the identity (no new account)"
      (with-redefs [oauth/exchange-code! (fn [_ _ _ _]
                                           {:provider "github" :subject "gh-link-1"
                                            :email "linkb@example.com" :email-verified? true :display-name "LB"})]
        (let [resp (router {:request-method :get :uri "/auth/github/callback"
                            :query-string "code=c&state=S"
                            :headers {"cookie" (str "gd_session=" session "; gd_oauth=S")}})]
          (is (str/includes? (get-in resp [:headers "Location"]) "/settings?linked=github"))
          (is (= (str (:id (core/authenticate-token (storage) session)))
                 (:account-id (core/find-identity (storage) "github" "gh-link-1")))
              "github attached to the signed-in account"))))
    (testing "GET /auth/identities lists the linked providers (no secrets)"
      (let [body (json/parse-string (:body (router {:request-method :get :uri "/auth/identities"
                                                    :headers {"cookie" (str "gd_session=" session)}}))
                                    true)]
        (is (= #{"password" "github"} (set (map :provider (:identities body)))))
        (is (not-any? :secret-data (:identities body)))))
    (testing "unlink github; unlinking the LAST identity is refused"
      (is (= 200 (:status (router {:request-method :post :uri "/auth/unlink"
                                   :headers {"cookie" (str "gd_session=" session)}
                                   :body (json/generate-string {:provider "github"})}))))
      (is (= 409 (:status (router {:request-method :post :uri "/auth/unlink"
                                   :headers {"cookie" (str "gd_session=" session)}
                                   :body (json/generate-string {:provider "password"})})))
          "can't remove the only remaining sign-in method"))
    (testing "linking an identity owned by ANOTHER account is a conflict"
      (let [mk (fn []
                 {:provider "github" :subject "gh-other" :email "othera@example.com"
                  :email-verified? true :display-name "A"})]
        (with-redefs [oauth/exchange-code! (fn [_ _ _ _] (mk))]
          (router {:request-method :get :uri "/auth/github/callback"
                   :query-string "code=c&state=S" :headers {"cookie" "gd_oauth=S"}}))
        (with-redefs [oauth/exchange-code! (fn [_ _ _ _] (mk))]
          (let [resp (router {:request-method :get :uri "/auth/github/callback"
                              :query-string "code=c&state=S"
                              :headers {"cookie" (str "gd_session=" session "; gd_oauth=S")}})]
            (is (str/includes? (get-in resp [:headers "Location"]) "error=identity_conflict"))))))
    (testing "the identities API requires auth"
      (is (= 401 (:status (router {:request-method :get :uri "/auth/identities"})))))))


(deftest ^:integration serves-login-and-account-pages
  (let [router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin
                                    :oauth-providers {"github" {:client-id "c" :client-secret "s"}}})]
    (testing "GET /login renders HTML with the password form + enabled social button"
      (let [resp (router {:request-method :get :uri "/login"})]
        (is (= 200 (:status resp)))
        (is (str/includes? (get-in resp [:headers "Content-Type"]) "text/html"))
        (is (str/includes? (:body resp) "Sign in"))
        (is (str/includes? (:body resp) "/auth/github/start"))))
    (testing "GET /account renders HTML"
      (is (= 200 (:status (router {:request-method :get :uri "/account"})))))
    (testing "GET /auth/providers lists the enabled oauth providers, no auth needed"
      (let [resp (router {:request-method :get :uri "/auth/providers"})
            body (json/parse-string (:body resp) true)]
        (is (= 200 (:status resp)))
        (is (:ok body))
        (is (= {:github true} (:providers body)))))
    (testing "GET /auth/me needs auth and returns the account when signed in"
      (is (= 401 (:status (router {:request-method :get :uri "/auth/me"}))))
      (let [session (set-cookie-token (router {:request-method :post :uri "/auth/signup"
                                               :body (json/generate-string {:email "me@example.com" :password "pw-me-123"})}))
            body (json/parse-string (:body (router {:request-method :get :uri "/auth/me"
                                                    :headers {"cookie" (str "gd_session=" session)}}))
                                    true)]
        (is (:ok body))
        (is (some? (get-in body [:account :id])))
        (is (nil? (get-in body [:account :email])) "unverified email is not yet primary")))))


(deftest ^:integration non-auth-path-falls-through
  (let [router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin})]
    (is (nil? (router {:request-method :get :uri "/editor"}))
        "a non-/auth path returns nil so the seam falls through")))


(deftest ^:integration password-reset-flow-through-http
  (let [sink (atom [])
        router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer sink)
                                    :app-origin origin})]
    (router {:request-method :post :uri "/auth/signup"
             :body (json/generate-string {:email "reset-me@example.com" :password "old-pw-123"})})
    (reset! sink [])
    (testing "forgot answers identically for known and unknown emails (no enumeration)"
      (let [known (router {:request-method :post :uri "/auth/forgot"
                           :body (json/generate-string {:email "reset-me@example.com"})})
            unknown (router {:request-method :post :uri "/auth/forgot"
                             :body (json/generate-string {:email "nobody@example.com"})})]
        (is (= (:status known) (:status unknown) 200))
        (is (= (json/parse-string (:body known)) (json/parse-string (:body unknown))))
        (is (= 1 (count @sink)) "only the real account got mail")))
    (let [live-session (set-cookie-token (router {:request-method :post :uri "/auth/login"
                                                  :body (json/generate-string {:email "reset-me@example.com" :password "old-pw-123"})}))
          link-token (-> (re-find #"/reset\?token=([^\s\"]+)" (:text (first @sink))) second)]
      (testing "the reset page serves"
        (is (= 200 (:status (router {:request-method :get :uri "/reset" :query-string (str "token=" link-token)})))))
      (testing "a short password is refused; the token survives"
        (is (= 400 (:status (router {:request-method :post :uri "/auth/reset"
                                     :body (json/generate-string {:token link-token :password "short"})})))))
      (testing "reset sets the new password, kills every session, single-use token"
        (is (= 200 (:status (router {:request-method :post :uri "/auth/reset"
                                     :body (json/generate-string {:token link-token :password "new-pw-456"})}))))
        (is (nil? (core/authenticate-token (storage) live-session)) "old session dead")
        (is (= 400 (:status (router {:request-method :post :uri "/auth/reset"
                                     :body (json/generate-string {:token link-token :password "again-789"})})))
            "token is single-use")
        (is (= 401 (:status (router {:request-method :post :uri "/auth/login"
                                     :body (json/generate-string {:email "reset-me@example.com" :password "old-pw-123"})})))
            "old password no longer works")
        (is (= 200 (:status (router {:request-method :post :uri "/auth/login"
                                     :body (json/generate-string {:email "reset-me@example.com" :password "new-pw-456"})})))
            "new password signs in")))))


(deftest ^:integration resend-verification-through-http
  (let [sink (atom [])
        router (routes/make-router {:storage (storage) :mailer (email/->CapturingMailer sink)
                                    :app-origin origin})
        session (set-cookie-token (router {:request-method :post :uri "/auth/signup"
                                           :body (json/generate-string {:email "resend-me@example.com" :password "pw-resend-1"})}))]
    (reset! sink [])
    (testing "a signed-in account with an unverified email gets a fresh link"
      (let [resp (router {:request-method :post :uri "/auth/resend-verification"
                          :headers {"cookie" (str "gd_session=" session)}})]
        (is (= 200 (:status resp)))
        (is (= 1 (count @sink)))
        (let [token (-> (re-find #"/auth/verify\?token=([^\s\"]+)" (:text (first @sink))) second)]
          (is (= "resend-me@example.com" (:primary-email (core/verify-email! (storage) token)))
              "the resent link verifies"))))
    (testing "unauthenticated resend is refused"
      (is (= 401 (:status (router {:request-method :post :uri "/auth/resend-verification"})))))
    (testing "once verified, resend sends nothing (no unverified identity) but still 200s"
      (reset! sink [])
      (is (= 200 (:status (router {:request-method :post :uri "/auth/resend-verification"
                                   :headers {"cookie" (str "gd_session=" session)}}))))
      (is (zero? (count @sink))))))


(deftest ^:integration csrf-cross-origin-post-rejected
  (let [router (routes/make-router {:storage (storage)
                                    :mailer (email/->CapturingMailer (atom []))
                                    :app-origin origin})]
    (testing "a state-changing POST carrying a cross-site Origin is 403 before dispatch"
      (let [resp (router {:request-method :post :uri "/auth/login"
                          :headers {"host" "app.graphden.dev"
                                    "origin" "https://evil.example.com"}
                          :body (json/generate-string {:email "csrf@x.z" :password "whatever12"})})]
        (is (= 403 (:status resp)))))
    (testing "a same-origin POST passes the CSRF gate (reaches the handler)"
      (let [resp (router {:request-method :post :uri "/auth/login"
                          :headers {"host" "app.graphden.dev"
                                    "origin" "https://app.graphden.dev"}
                          :body (json/generate-string {:email "nobody@x.z" :password "whatever12"})})]
        (is (not= 403 (:status resp)) "invalid creds 401, not the CSRF 403")))
    (testing "an absent Origin (API/curl client) is not blocked"
      (let [resp (router {:request-method :post :uri "/auth/login"
                          :headers {"host" "app.graphden.dev"}
                          :body (json/generate-string {:email "nobody2@x.z" :password "whatever12"})})]
        (is (not= 403 (:status resp)))))))
