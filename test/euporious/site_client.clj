(ns euporious.site-client
  "Test helpers: the real site handlers (family, OTS, Ferienwohnung) on an in-memory XTDB node,
  and a minimal browser to talk to them. Mails are captured in `sent`."
  (:require [clojure.string :as str]
            [com.biffweb.xtdb :as biff.xtdb]
            [euporious.email :as email]
            [euporious.family :as family]
            [euporious.fewo :as fewo]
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
(def fewo-host "family.bickels-ferienwohnungen.de")

(def ^:dynamic *ctx* nil)
(def ^:dynamic *handler* nil)
(def sent (atom []))

(defn with-system
  "Fixture (use with :once): starts the node and binds *ctx* and *handler*."
  [run]
  (do
    (let [xtdb (biff.xtdb/module)
          ctx  ((:biff.core/start xtdb) {:biff.xtdb/storage       :memory
                                         :biff.xtdb/log           :memory
                                         :biff.ring/cookie-secret cookie-secret
                                         :family/emails           (str "oma@example.de, opa@example.de, "
                                                                       settings/admin-email)
                                         :fewo/emails             (str "Mama <mama@example.com>, "
                                                                       "Oliver <oliver@example.com>, "
                                                                       "Ben Beispiel <ben@example.com>, "
                                                                       "anna@example.com")
                                         :fewo/approvers          "mama@example.com, oliver@example.com"
                                         :fewo/notify             "Sabine <sabine@example.com>"})]
      (try
        (binding [*ctx*     ctx
                  *handler* (sites/handler [family/site secrets/site fewo/site])]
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
  the anti-forgery token of the client's session in the x-csrf-token header.
  `body` (bytes) with `content-type` for multipart uploads."
  [client method host uri & {:keys [params token headers body content-type]}]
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
                                        token   (assoc "x-csrf-token" token)
                                        body    (assoc "content-type" content-type
                                                       "content-length" (str (alength ^bytes body))))}
                     (when body
                       {:body (java.io.ByteArrayInputStream. body)})))]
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

(defn session-token [client]
  (:ring.middleware.anti-forgery/anti-forgery-token (session client)))

(defn send-code [client host email]
  (request client :post host "/_biff/auth/send-code"
           :token (token client host (if (#{family-host fewo-host} host) "/" "/signin"))
           :params {:email email}))

(defn verify-code [client host email code]
  (request client :post host "/_biff/auth/verify-code"
           :token (session-token client)
           :params {:email email :code code}))

(defn last-code-for [email]
  (:code (last (filter #(= email (:to %)) @sent))))

(defn user-id [email]
  (-> (biff.xtdb/q *ctx* {:select [:xt/id] :from [:user] :where [:= :user/email email]})
      first :xt/id))

(defn sign-in
  "Signs `client` in on `host` as `email` and returns the client."
  [client host email]
  (send-code client host email)
  (verify-code client host email (last-code-for email))
  client)
