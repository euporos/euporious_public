(ns euporious.signin-test
  "Sign-in end to end, through the real site handlers and biff.authenticate,
  against an in-memory XTDB node. Mails are captured instead of sent."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [com.biffweb.xtdb :as biff.xtdb]
            [euporious.email :as email]
            [euporious.family :as family]
            [euporious.secrets :as secrets]
            [euporious.settings :as settings]
            [euporious.sites :as sites]
            [ring.middleware.session.cookie :as cookie]
            [ring.middleware.session.store :as session-store])
  (:import [java.util Base64]))

(def cookie-secret "AAAAAAAAAAAAAAAAAAAAAA==")
(def store (cookie/cookie-store {:key (.decode (Base64/getDecoder) ^String cookie-secret)}))

(def family-host "family.olivermotz.net")
(def ots-host "ots.olivermotz.net")

(def ^:dynamic *ctx* nil)
(def ^:dynamic *handler* nil)
(def sent (atom []))

(use-fixtures :once
  (fn [run]
    (let [xtdb (biff.xtdb/module)
          ctx  ((:biff.core/start xtdb) {:biff.xtdb/storage       :memory
                                         :biff.xtdb/log           :memory
                                         :biff.ring/cookie-secret cookie-secret
                                         :family/emails           "oma@example.de, opa@example.de"})]
      (try
        (binding [*ctx*     ctx
                  *handler* (sites/handler [family/site secrets/site])]
          (with-redefs [email/send-email (fn [_ctx opts] (swap! sent conj opts) true)]
            (run)))
        (finally ((:biff.core/stop xtdb) ctx))))))

;;; A minimal browser: one cookie jar (a single session cookie) per client.

(defn client [] (atom nil))

(defn header
  "Response header by name, whatever its case."
  [resp header-name]
  (some (fn [[k v]] (when (= header-name (str/lower-case k)) v))
        (:headers resp)))

(defn request
  "Sends a request as `client`. Parameters go into the query string; POSTs carry
  the anti-forgery token of the client's session in the x-csrf-token header."
  [client method host uri & {:keys [params token headers]}]
  (let [resp (*handler*
              (merge *ctx*
                     {:request-method method
                      :scheme         :https
                      :uri            uri
                      :query-string   (some->> params
                                               (map (fn [[k v]]
                                                      (str (name k) "="
                                                           (java.net.URLEncoder/encode (str v) "UTF-8"))))
                                               (str/join "&"))
                      :headers        (cond-> (merge {"host" host} headers)
                                        @client (assoc "cookie" @client)
                                        token   (assoc "x-csrf-token" token))}))]
    (when-some [set-cookie (first (header resp "set-cookie"))]
      (reset! client (first (str/split set-cookie #";"))))
    resp))

(defn session
  "The decrypted session of `client`."
  [client]
  (when-some [c @client]
    (session-store/read-session store (java.net.URLDecoder/decode (subs c (count "ring-session=")) "UTF-8"))))

(defn token
  "Loads `uri` and returns the anti-forgery token of the form on it."
  [client host uri]
  (second (re-find #"name=\"__anti-forgery-token\" value=\"([^\"]+)\""
                   (:body (request client :get host uri)))))

(defn location [resp] (header resp "location"))

(defn send-code [client host email]
  (request client :post host "/_biff/auth/send-code"
           :token (token client host (if (= host family-host) "/" "/signin"))
           :params {:email email}))

(defn verify-code [client host email code]
  (request client :post host "/_biff/auth/verify-code"
           :token (:ring.middleware.anti-forgery/anti-forgery-token (session client))
           :params {:email email :code code}))

(defn last-code-for [email]
  (:code (last (filter #(= email (:to %)) @sent))))

(defn user-id [email]
  (-> (biff.xtdb/q *ctx* {:select [:xt/id] :from [:user] :where [:= :user/email email]})
      first :xt/id))

;;; Tests ----------------------------------------------------------------------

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
        (is (= (str "https://" family-host "/?error=invalid-code&sent-to=oma%40example.de")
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
        (verify-code c2 family-host "oma@example.de" (last-code-for "oma@example.de"))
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
      (request c :post family-host "/_biff/auth/signout" :token (:ring.middleware.anti-forgery/anti-forgery-token (session c)))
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
      (is (str/includes? (location resp) "error=invalid-code"))
      (is (nil? (:uid (session c)))))))

(deftest failed-attempts-test
  (testing "after three wrong codes the right one is refused too"
    (let [c     (client)
          email "opa@example.de"]
      (send-code c family-host email)
      (let [code  (last-code-for email)
            wrong (if (= code "000000") "111111" "000000")]
        (dotimes [_ sites/max-failed-attempts]
          (verify-code c family-host email wrong))
        (verify-code c family-host email code)
        (is (nil? (:uid (session c))))))))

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
