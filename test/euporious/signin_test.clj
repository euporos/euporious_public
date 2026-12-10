(ns euporious.signin-test
  "Sign-in end to end, through the real site handlers and biff.authenticate,
  against an in-memory XTDB node."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [com.biffweb.xtdb :as biff.xtdb]
            [euporious.family :as family]
            [euporious.fewo :as fewo]
            [euporious.settings :as settings]
            [euporious.site-client :refer [*ctx* client family-host last-code-for location
                                           ots-host request send-code sent session
                                           session-token store token user-id verify-code
                                           with-system]]
            [euporious.sites :as sites]
            [ring.middleware.session.store :as session-store]))

(use-fixtures :once with-system)

(defn follow
  "GETs the page a sign-in redirect points to."
  [c resp]
  (let [uri    (java.net.URI. (location resp))
        params (into {} (for [kv (str/split (or (.getRawQuery uri) "") #"&")
                              :let [[k v] (str/split kv #"=" 2)]
                              :when (seq k)]
                          [(keyword k) (java.net.URLDecoder/decode (or v "") "UTF-8")]))]
    (request c :get (.getHost uri) (.getPath uri) :params params)))

(deftest family-signin-test
  (let [c (client)]
    (testing "a non-allowlisted address gets invalid-email and no mail"
      (let [before (count @sent)
            resp   (send-code c family-host "fremd@example.de")]
        (is (= 303 (:status resp)))
        (is (= (str "https://" family-host "/?error=invalid-email") (location resp)))
        (is (= before (count @sent)))))
    (testing "an allowlisted address gets a code (address is normalized)"
      (let [resp (send-code c family-host " Oma@Example.de ")]
        (is (= (str "https://" family-host "/?sent-to=oma%40example.de") (location resp)))
        (is (re-matches #"\d{6}" (last-code-for "oma@example.de")))
        (is (= 10 (:code-minutes (last @sent))))
        (is (false? (:user-exists (last @sent))))))
    (testing "the code page is the home page with ?sent-to="
      (is (str/includes? (:body (request c :get family-host "/" :params {:sent-to "oma@example.de"}))
                         "Code eingeben")))
    (testing "a wrong code fails and leaves the session signed out"
      (let [code  (last-code-for "oma@example.de")
            wrong (if (= code "000000") "111111" "000000")
            resp  (verify-code c family-host "oma@example.de" wrong)]
        (is (= (str "https://" family-host "/?error=invalid-code&sent-to=oma%40example.de&left=2")
               (location resp)))
        (is (nil? (:uid (session c))))))
    (testing "the right code signs a brand-new user in on the first attempt"
      (is (nil? (user-id "oma@example.de")))
      (let [resp (verify-code c family-host "oma@example.de" (last-code-for "oma@example.de"))]
        (is (= (str "https://" family-host "/") (location resp)))
        (is (uuid? (:uid (session c))))
        (is (= (user-id "oma@example.de") (:uid (session c))))
        (is (= :family (:site (session c)))))
      (is (= 200 (:status (request c :get family-host "/kassette/01")))))
    (testing "a code works only once"
      (let [c2 (client)]
        (token c2 family-host "/")
        (let [resp (verify-code c2 family-host "oma@example.de" (last-code-for "oma@example.de"))]
          (is (str/includes? (location resp) "error=no-code"))
          (is (str/includes? (:body (follow c2 resp))
                             "keinen gültigen Code")))
        (is (nil? (:uid (session c2))))))
    (testing "signing in again finds the existing user"
      (let [c2 (client)]
        (send-code c2 family-host "oma@example.de")
        (is (true? (:user-exists (last @sent))))
        (verify-code c2 family-host "oma@example.de" (last-code-for "oma@example.de"))
        (is (= (user-id "oma@example.de") (:uid (session c2))))
        (is (= 1 (count (biff.xtdb/q *ctx* {:select [:xt/id] :from [:user]
                                            :where [:= :user/email "oma@example.de"]}))))))
    (testing "sign-out"
      (request c :post family-host "/_biff/auth/signout" :token (session-token c))
      (is (nil? (:uid (session c))))
      (is (= 303 (:status (request c :get family-host "/kassette/01")))))))

(deftest csrf-test
  (testing "the auth routes sit behind the site's anti-forgery check"
    (let [c (client)]
      (token c family-host "/")
      (is (= 403 (:status (request c :post family-host "/_biff/auth/send-code"
                                   :params {:email "oma@example.de"})))))))

(deftest expired-code-test
  (let [c     (client)
        email "opa@example.de"
        {:biff.core/keys [kv-get kv-set]} *ctx*]
    (send-code c family-host email)
    (let [record (kv-get *ctx* :biff.auth/signin email)]
      (is (some? record))
      (kv-set *ctx* :biff.auth/signin email
              (update record :biff-auth-signin/created-at
                      #(.minusSeconds ^java.time.Instant % (* 60 (inc family/code-minutes))))))
    (let [resp (verify-code c family-host email (last-code-for email))]
      (is (str/includes? (location resp) "error=code-expired"))
      (is (nil? (:uid (session c)))))))

(deftest failed-attempts-test
  (testing "after three wrong codes the right one is refused too"
    (let [c     (client)
          email "opa@example.de"]
      (send-code c family-host email)
      (let [code  (last-code-for email)
            wrong (if (= code "000000") "111111" "000000")]
        (is (str/includes? (location (verify-code c family-host email wrong)) "left=2"))
        (is (str/includes? (location (verify-code c family-host email wrong)) "left=1"))
        (is (str/includes? (location (verify-code c family-host email wrong)) "error=code-locked"))
        (let [resp (verify-code c family-host email code)]
          (testing "and the page says the code is locked, not that it is wrong"
            (is (str/includes? (location resp) "error=code-locked"))
            (is (str/includes? (:body (follow c resp))
                               "jetzt gesperrt"))))
        (is (nil? (:uid (session c))))
        (testing "a locked code does not hold back a new one"
          (let [n (count @sent)]
            (is (str/includes? (location (send-code c family-host email)) "/?sent-to="))
            (is (= (inc n) (count @sent)))
            (verify-code c family-host email (last-code-for email))
            (is (uuid? (:uid (session c))))))))))

(deftest resend-pause-test
  (testing "a second request within two minutes sends no new code, the first stays valid"
    (let [c     (client)
          email "oma@example.de"
          n     (count @sent)]
      (send-code c family-host email)
      (let [code (last-code-for email)
            resp (send-code c family-host email)]
        (is (= (str "https://" family-host "/?error=already-sent&sent-to=oma%40example.de")
               (location resp)))
        (is (= (inc n) (count @sent)) "only one mail")
        (is (str/includes? (:body (follow c resp))
                           "gerade eben schon einen Code"))
        (testing "after the pause a new code is sent"
          (let [{:biff.core/keys [kv-get kv-set]} *ctx*]
            (kv-set *ctx* :biff.auth/signin email
                    (update (kv-get *ctx* :biff.auth/signin email) :biff-auth-signin/created-at
                            #(.minusSeconds ^java.time.Instant % (inc sites/resend-pause-seconds)))))
          (is (str/includes? (location (send-code c family-host email)) "/?sent-to="))
          (is (= (+ 2 n) (count @sent))))
        (testing "the code mail says only the newest code counts"
          (doseq [f [family/signin-code-email fewo/signin-code-email]]
            (is (str/includes? (:text (f {:to email :code "123456"}))
                               "nur der Code aus der neuesten"))))
        ;; tests run in random order and share the node: leave no pending code
        ((:biff.core/kv-set *ctx*) *ctx* :biff.auth/signin email nil)))))

(deftest cross-site-session-test
  (let [c (client)]
    (send-code c family-host "opa@example.de")
    (verify-code c family-host "opa@example.de" (last-code-for "opa@example.de"))
    (is (uuid? (:uid (session c))))
    (testing "the family session is not a sign-in on the OTS site"
      (let [resp (request c :get ots-host "/ots/new")]
        (is (= 303 (:status resp)))
        (is (str/includes? (location resp) "/signin?error=not-signed-in"))))
    (testing "and still one on the family site"
      (is (= 200 (:status (request c :get family-host "/kassette/01")))))))

(deftest ots-signin-test
  (testing "only the admin address can sign in on the OTS site"
    (let [c (client)]
      (is (str/includes? (location (send-code c ots-host "oma@example.de")) "/signin?error=invalid-email"))
      (is (= (str "https://" ots-host "/signin?sent-to="
                  (java.net.URLEncoder/encode settings/admin-email "UTF-8"))
             (location (send-code c ots-host settings/admin-email))))
      (let [resp (verify-code c ots-host settings/admin-email (last-code-for settings/admin-email))]
        (is (= (str "https://" ots-host "/") (location resp)))
        (is (= :secrets (:site (session c)))))
      (is (= 200 (:status (request c :get ots-host "/ots/new")))))))

(deftest session-without-user-test
  (testing "a valid session cookie whose :uid has no user document is signed out"
    (let [c (client)]
      (reset! c (str "ring-session="
                     (java.net.URLEncoder/encode
                      (session-store/write-session store nil {:uid (random-uuid) :site :family})
                      "UTF-8")))
      (is (uuid? (:uid (session c))))
      (is (= 303 (:status (request c :get family-host "/kassette/01"))))
      (is (= 403 (:status (request c :get family-host "/video/01.mp4"))))
      (is (str/includes? (:body (request c :get family-host "/")) "Code anfordern")))))

(deftest unknown-host-test
  (is (= 404 (:status (request (client) :get "evil.example" "/"))))
  (is (= 404 (:status (request (client) :get (str "x." family-host) "/")))))
