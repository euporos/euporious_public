(ns euporious.sites
  "Host-based multi-site support.

  Every site served by this process is described by one map, defined next to
  its feature code (e.g. `euporious.tv-archiv/site`) and listed in
  `euporious/sites`:

    {:id        :tv-archiv                 ; keyword, unique
     :hosts     #{\"tobys-archiv.de\"}     ; exact Host matches (no port), prod
     :dev-hosts #{\"tv.localhost\"}        ; only honoured when :euporious/dev-hosts? is true
     :modules   [home/module ...]          ; Biff modules whose :routes/:api-routes this site serves
     :name      \"Familienvideos\"         ; optional: shown in sign-in emails (default settings/app-name)
     :auth      {:emails #{\"a@b.c\"}}     ; optional: email sign-in, restricted to this allowlist
                                           ;   (see auth-module for :recaptcha?, :code-minutes)
     :email-templates {:signin-code f}     ; optional: per-site mail templates (euporious.email)
     :on-error  (fn [ctx] response)        ; optional: own 404/500 pages (default ui/on-error)
     :headers   {\"X-Robots-Tag\" \"noindex\"}} ; optional: added to every response of the site

  Everything else is derived from that list: host lookup, one Reitit handler
  per site, the per-site sign-in routes (biff.authenticate), and the global
  module list Biff uses for background tasks and :biff.core/on-tx.

  Feature modules keep their routes under :routes / :api-routes. They must not
  be renamed to :biff.ring/routes: biff.ring would then serve every route on
  every host."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [com.biffweb.authenticate :as biff.auth]
            [euporious.auth :as auth]
            [euporious.email :as email]
            [euporious.lib :as lib]
            [euporious.middleware :as mid]
            [reitit.ring.coercion :as coercion]))

(defn strip-port [host]
  (some-> host (str/replace #":\d+$" "") str/lower-case))

(defn host-index
  "Map of host -> site. Dev hosts are only included when `dev?`. Throws if two
  sites claim the same host."
  [sites dev?]
  (reduce (fn [index {:keys [id hosts dev-hosts] :as site}]
            (reduce (fn [index host]
                      (when-some [other (get index host)]
                        (throw (ex-info (str "Host " host " claimed by both " (:id other) " and " id)
                                        {:host host})))
                      (assoc index host site))
                    index
                    (concat hosts (when dev? dev-hosts))))
          {}
          sites))

(defn parse-emails
  "Comma/whitespace separated addresses (a config.env value) -> lower-case set."
  [s]
  (into #{}
        (comp (map str/trim) (remove str/blank?) (map str/lower-case))
        (str/split (or s "") #"[,\s]+")))

(defn allowed-emails
  "`emails` is either a set, a config key whose value is a comma-separated
  list (config.env is only read at startup: changing it needs a service restart,
  not a code change), or a function of ctx returning a set (for sites that
  parse their own config format, e.g. euporious.fewo with `Name <email>`)."
  [ctx emails]
  (cond
    (keyword? emails) (parse-emails (get ctx emails))
    (fn? emails)      (set (emails ctx))
    :else             emails))

(defn send-signin-code
  ":biff.auth/send-email. Ignores Biff's English default subject/text and
  renders the site's own :signin-code template from the code."
  [ctx {:keys [to code]}]
  (email/send-email ctx {:template     :signin-code
                         :to           to
                         :code         code
                         :code-minutes (:biff.auth/code-expiry-minutes ctx)
                         :user-exists  (some? (auth/get-user-id ctx to))}))

(defn wrap-captcha-setting
  "Decides per request whether the sign-in code form needs a captcha: not on
  sites with :recaptcha? false, and not while the reCAPTCHA keys are missing
  (dev). biff.authenticate refuses to run with neither a captcha nor
  :biff.auth/skip-captcha."
  [handler recaptcha?]
  (fn [ctx]
    (handler (cond-> ctx
               (or (not recaptcha?) (not (auth/recaptcha-configured? ctx)))
               (assoc :biff.auth/skip-captcha true)))))

(def max-failed-attempts 3)

(def resend-pause-seconds
  "A new code within this time of the last one is not sent: every new code
  replaces the previous one, so a second click on a slow send (SMTP can take
  20 s) used to leave people holding a mail with a dead code."
  120)

(defn- signin-record
  "biff.authenticate's pending code for `email` (kv namespace :biff.auth/signin):
  {:biff-auth-signin/created-at Instant, :biff-auth-signin/failed-attempts n, …}"
  [ctx email]
  (when-not (str/blank? email)
    ((:biff.core/kv-get ctx) ctx :biff.auth/signin email)))

(defn- seconds-since [^java.time.Instant t]
  (.getSeconds (java.time.Duration/between t (java.time.Instant/now))))

(defn- signin-redirect [signin-page query]
  {:status  303
   :headers {"location" (str signin-page "?"
                             (str/join "&" (for [[k v] query]
                                             (str (name k) "="
                                                  (java.net.URLEncoder/encode (str v) "UTF-8")))))}})

(defn wrap-signin-guards
  "Around biff.authenticate's routes:

  - send-code: while a code for the address is younger than
    `resend-pause-seconds` and not locked, no new one is made; the code page
    is shown again with error=already-sent.
  - verify-code: Biff reports every failure as error=invalid-code. This
    tells the cases apart: code-locked (three wrong attempts), code-expired,
    no-code (none pending, e.g. already used), or invalid-code with
    left=<attempts left>."
  [handler {:keys [signin-page code-minutes email-valid?]}]
  (fn [{:keys [uri params request-method] :as ctx}]
    (let [email (some-> (:email params) str/trim str/lower-case)]
      (cond
        (not= :post request-method)
        (handler ctx)

        (str/ends-with? uri "/send-code")
        (let [{:biff-auth-signin/keys [created-at failed-attempts]} (signin-record ctx email)]
          ;; Pending codes are kept per address, not per site: check this
          ;; site's allowlist first, so the pause never answers for another site.
          (if (and created-at
                   (email-valid? ctx email)
                   (< (or failed-attempts 0) max-failed-attempts)
                   (< (seconds-since created-at) resend-pause-seconds))
            (signin-redirect signin-page {:error "already-sent" :sent-to email})
            (handler ctx)))

        (str/ends-with? uri "/verify-code")
        (let [resp (handler ctx)]
          (if-not (some-> (get-in resp [:headers "location"]) (str/includes? "error=invalid-code"))
            resp
            (let [{:biff-auth-signin/keys [created-at failed-attempts]} (signin-record ctx email)]
              (signin-redirect
               signin-page
               (cond
                 (nil? created-at)
                 {:error "no-code" :sent-to email}

                 (>= (seconds-since created-at) (* 60 code-minutes))
                 {:error "code-expired" :sent-to email}

                 (>= failed-attempts max-failed-attempts)
                 {:error "code-locked" :sent-to email}

                 :else
                 {:error "invalid-code" :sent-to email
                  :left (- max-failed-attempts failed-attempts)})))))

        :else
        (handler ctx)))))

(defn auth-module
  "Sign-in by emailed code for one site (biff.authenticate's routes under
  /_biff/auth/); only allowlisted emails can sign in.

  Site-level options next to the biff.auth ones:
    :emails        set of addresses, a config key or a fn of ctx (see `allowed-emails`)
    :recaptcha?    false to skip reCAPTCHA on this site (default true)
    :code-minutes  lifetime of the sign-in code (default 10)

  The site renders its own sign-in page at :biff.auth/signin-page (default
  /signin): Biff redirects there with ?sent-to=<email> once the code is out,
  and with ?error=invalid-email|captcha|send-failed, and (from
  `wrap-signin-guards`) already-sent, invalid-code (+ left=n), code-locked,
  code-expired, no-code. After
  sign-in it redirects to :biff.auth/app-path (default /)."
  [{:keys [emails recaptcha? code-minutes] :or {recaptcha? true code-minutes 10} :as auth}]
  (let [options (merge biff.auth/recaptcha-config
                       {:biff.auth/app-path    "/"
                        :biff.auth/signin-page "/signin"}
                       (dissoc auth :emails :recaptcha? :code-minutes)
                       {:biff.auth/code-expiry-minutes  code-minutes
                        :biff.auth/max-failed-attempts  max-failed-attempts
                        :biff.auth/include-signin-page  false
                        ;; mid/wrap-site-defaults already puts
                        ;; ring.middleware.anti-forgery around every site route.
                        :biff.auth/skip-csrf-protection true
                        :biff.auth/send-email           #'send-signin-code
                        :biff.auth/get-user-id          #'auth/get-user-id
                        :biff.auth/create-user          #'auth/create-user
                        :biff.auth/email-valid?
                        (fn [ctx email]
                          (and (auth/email-valid? ctx email)
                               (contains? (allowed-emails ctx emails) email)))})]
    {:routes [["" {:middleware [[wrap-captcha-setting recaptcha?]
                                [wrap-signin-guards
                                 {:signin-page  (:biff.auth/signin-page options)
                                  :code-minutes code-minutes
                                  :email-valid? (:biff.auth/email-valid? options)}]]}
               (biff.auth/routes options)]]}))

(defn site-modules
  "The modules whose routes a site serves (including its auth module)."
  [{:keys [modules auth]}]
  (cond-> (vec modules)
    auth (conj (auth-module auth))))

(defn all-modules
  "The global module list for Biff (lifecycle, background tasks, on-tx).
  `base-modules` are modules without routes that every deployment needs.
  The per-site auth modules only carry routes, so they are not part of it."
  [base-modules sites]
  (vec (distinct (concat base-modules (mapcat :modules sites)))))

(defn wrap-site-headers [handler {:keys [headers]}]
  (if (empty? headers)
    handler
    (fn [req]
      (some-> (handler req) (update :headers merge headers)))))

(defn wrap-site-error
  "Renders exceptions with the site's :on-error page, else with the request's
  :biff.ring/on-error (the shared ui frame). Catches Throwable, which
  biff.ring/wrap-internal-error further out does not: a failed assertion would
  otherwise end as a plain-text 500."
  [handler {:keys [on-error]}]
  (fn [req]
    (try
      (handler req)
      (catch Throwable t
        (if-some [on-error (or on-error (:biff.ring/on-error req))]
          (do (log/error t "Exception while handling request")
              (on-error (assoc req :status 500 :ex t)))
          (throw t))))))

(defn site-routes [site]
  (let [modules (site-modules site)]
    [["" {:middleware [mid/wrap-site-defaults
                       coercion/coerce-request-middleware
                       coercion/coerce-response-middleware]}
      (keep :routes modules)]
     ["" {:middleware [mid/wrap-api-defaults]}
      (keep :api-routes modules)]]))

(defn site-handlers
  "Map of site id -> compiled Ring handler."
  [sites]
  (into {}
        (for [site sites]
          [(:id site) (-> (lib/reitit-handler {:routes   (site-routes site)
                                               :on-error (:on-error site)})
                          (wrap-site-error site)
                          (wrap-site-headers site))])))

(def not-found
  {:status 404
   :headers {"content-type" "text/plain; charset=utf-8"}
   :body "Not found"})

(defn handler
  "Dispatches on the Host header. Unknown hosts get a plain 404.

  Also sets :euporious/base-url to the requested site, so absolute URLs (the
  OTS share links) point back to the site the user is on. This is only safe
  because the host has to be a registered one."
  [sites]
  (let [handlers (site-handlers sites)
        index    {true  (host-index sites true)
                  false (host-index sites false)}]
    (fn [{:keys [euporious/dev-hosts? scheme headers] :as req}]
      (let [raw-host (get headers "host")
            site     (get-in index [(boolean dev-hosts?) (strip-port raw-host)])]
        (if-not site
          not-found
          ((handlers (:id site))
           (cond-> (assoc req
                          :site site
                          :euporious/base-url (str (name scheme) "://" (str/lower-case raw-host)))
             (:on-error site) (assoc :biff.ring/on-error (:on-error site)))))))))
