(ns euporious.fewo
  "Family booking site for the vacation apartment
  (family.bickels-ferienwohnungen.de).

  Family members sign in (allowlist FEWO_EMAILS, code by mail, no
  registration) and request stays; approvers (FEWO_APPROVERS) confirm or
  decline; confirmations and cancellations are mailed to FEWO_NOTIFY (Sabine).
  See euporious.fewo.config for the config format.

  Like euporious.family: own page frame and CSS, nothing from third parties,
  no JavaScript; every state change is a POST with the CSRF token."
  (:require [clojure.string :as str]
            [com.biffweb.xtdb :as biff.xtdb]
            [euporious.fewo.config :as config]
            [euporious.ui :as ui]
            [ring.middleware.anti-forgery :as csrf]
            [rum.core :as rum]))

(def site-name "Bickels Ferienwohnung Familie")
(def code-minutes 10)

;;; Helpers --------------------------------------------------------------------

(defn form
  "POST + CSRF token, without biff/form's inline style (blocked by the CSP)."
  [{:keys [hidden] :as opts} & body]
  (into [:form (-> (merge {:method "post"} opts) (dissoc :hidden))]
        (concat
         (for [[k v] (assoc hidden "__anti-forgery-token" csrf/*anti-forgery-token*)
               :when (some? v)]
           [:input {:type "hidden" :name (name k) :value v}])
         body)))

;;; Page frame -----------------------------------------------------------------

(defn page
  "The site's own frame: own CSS and fonts only, no CDN, no JavaScript."
  [{:keys [title user body-class]} & body]
  [:html {:lang "de"}
   [:head
    [:meta {:charset "utf-8"}]
    [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
    [:meta {:name "robots" :content "noindex, nofollow"}]
    [:meta {:name "referrer" :content "no-referrer"}]
    [:meta {:name "color-scheme" :content "light dark"}]
    [:title (if title (str title " · Ferienwohnung") "Ferienwohnung · Familie")]
    [:link {:rel "icon" :href (ui/static-path "/img/fewo-icon.svg") :type "image/svg+xml"}]
    [:link {:rel "stylesheet" :href (ui/static-path "/css/fewo.css")}]]
   [:body (when body-class {:class body-class})
    [:header.masthead
     [:a.brand {:href "/"}
      [:span.brand-mark "⌂"]
      [:span "Ferienwohnung"]
      [:span.brand-sub "für die Familie"]]
     (when user
       [:nav
        [:a {:href "/"} "Kalender"]
        [:a {:href "/anfrage"} "Neue Anfrage"]
        (form {:action "/_biff/auth/signout" :class "inline"}
          [:button.linkish {:type "submit"} "Abmelden"])])]
    (into [:main] body)]])

(defn render [& args]
  {:status  200
   :headers {"content-type" "text/html; charset=utf-8"}
   :body    (str "<!DOCTYPE html>\n" (rum/render-static-markup (apply page args)))})

(defn on-error
  "Error pages for this site (404s from routing, 500s from euporious.sites)."
  [{:keys [status] :as _ctx}]
  (assoc (render {:title "Fehler"}
                 [:section.narrow
                  [:h1 (if (= status 404) "Diese Seite gibt es nicht." "Da ist etwas schiefgegangen.")]
                  [:p [:a {:href "/"} "Zum Kalender"]]])
         :status status))

;;; Signed-in user ---------------------------------------------------------------

(defn user-email [ctx uid]
  (-> (biff.xtdb/q ctx {:select [:user/email] :from [:user] :where [:= :xt/id uid]})
      first
      :user/email))

(defn current-user
  "The signed-in member, or nil. Someone removed from FEWO_EMAILS counts as
  signed out, even with a valid session."
  [{:keys [session] :as ctx}]
  (when-some [uid (:uid session)]
    (let [cfg (config/from-ctx ctx)]
      (when-some [email (user-email ctx uid)]
        (when (config/member? cfg email)
          {:id        uid
           :email     email
           :name      (config/member-name cfg email)
           :approver? (config/approver? cfg email)})))))

(def ^:private next-path-re #"/(anfrage|aufenthalt/[0-9a-f-]{36})")

(defn wrap-signed-in
  "Only members get through, with :fewo/user and :fewo/config in ctx. A GET
  from a signed-out visitor (e.g. a link from a mail) remembers the path in the
  session, so the sign-in ends on that page instead of the calendar."
  [handler]
  (fn [{:keys [session request-method uri] :as ctx}]
    (if-some [user (current-user ctx)]
      (handler (assoc ctx :fewo/user user :fewo/config (config/from-ctx ctx)))
      (cond-> {:status 303 :headers {"location" "/?error=not-signed-in"}}
        (and (= :get request-method) (re-matches next-path-re (or uri "")))
        (assoc :session (assoc session :fewo/next uri))))))

;;; Sign-in --------------------------------------------------------------------

(def error-messages
  {"invalid-email" (str "Diese Adresse ist nicht freigeschaltet. Bitte prüfe die Schreibweise "
                        "– oder frag nach, ob sie aufgenommen werden kann.")
   "send-failed"   "Die E-Mail konnte nicht verschickt werden. Bitte versuch es später noch einmal."
   "invalid-code"  (str "Der Code stimmt nicht oder ist abgelaufen (er gilt " code-minutes
                        " Minuten, höchstens drei Versuche). Fordere einfach einen neuen an.")
   "not-signed-in" "Bitte melde dich zuerst an."})

(defn error-alert [{:keys [params]}]
  (when-some [error (:error params)]
    [:p.alert (get error-messages error "Es ist ein Fehler aufgetreten.")]))

(defn signin-page
  "`?email=` prefills the address field, as on the video site."
  [{:keys [params] :as ctx}]
  (render {:title "Anmelden" :body-class "signin"}
          [:section.narrow
           [:h1 "Unsere Ferienwohnung"]
           [:p.lede "Belegung ansehen und Aufenthalte anfragen – nur für die Familie."]
           (form {:action "/_biff/auth/send-code"
                  :class  "stack"}
             [:label {:for "email"} "Deine E-Mail-Adresse"]
             [:input#email (cond-> {:name "email" :type "email" :autocomplete "email"
                                    :required true :inputmode "email" :autofocus true}
                             (string? (:email params)) (assoc :value (:email params)))]
             [:button {:type "submit"} "Code anfordern"])
           (error-alert ctx)
           [:p.hint "Du bekommst einen 6-stelligen Code per E-Mail. Danach bleibst du auf "
            "diesem Gerät ein Jahr lang angemeldet."]]))

(defn enter-code-page
  "Second step: Biff redirects to /?sent-to=<email> once the code is out (and
  again with error=invalid-code after a wrong one)."
  [{:keys [params] :as ctx}]
  (let [email (:sent-to params)]
    (render {:title "Code eingeben" :body-class "signin"}
            [:section.narrow
             [:h1 "Code eingeben"]
             [:p.lede "Wir haben dir einen Code an " [:strong email] " geschickt. "
              "Er gilt " code-minutes " Minuten."]
             (form {:action "/_biff/auth/verify-code"
                    :hidden {:email email}
                    :class  "stack"}
               [:label {:for "code"} "6-stelliger Code"]
               [:input#code.code {:name "code" :type "text" :inputmode "numeric"
                                  :autocomplete "one-time-code" :pattern "[0-9]{6}"
                                  :maxlength 6 :required true :autofocus true}]
               [:button {:type "submit"} "Anmelden"])
             (error-alert ctx)
             (form {:action "/_biff/auth/send-code"
                    :hidden {:email email}
                    :class  "inline"}
               [:p.hint "Keine E-Mail bekommen? Schau auch im Spam-Ordner nach, oder "
                [:button.linkish {:type "submit"} "schick mir einen neuen Code"] "."])])))

(defn signin-code-email [{:keys [to code]}]
  {:to      to
   :subject (str "Dein Code für die Ferienwohnung: " code)
   :text    (str "Hallo,\n\n"
                 "hier ist dein Code für die Anmeldung bei der Ferienwohnung:\n\n"
                 code "\n\n"
                 "Gib ihn auf der Anmeldeseite ein. Er gilt " code-minutes " Minuten.\n\n"
                 "Wenn du keinen Code angefordert hast, kannst du diese E-Mail einfach ignorieren.")
   :html    (rum/render-static-markup
             [:html
              [:body
               [:p "Hallo,"]
               [:p "hier ist dein Code für die Anmeldung bei der Ferienwohnung:"]
               [:p {:style {:font-size "2rem" :letter-spacing "0.15em" :font-weight "bold"}} code]
               [:p "Gib ihn auf der Anmeldeseite ein. Er gilt " code-minutes " Minuten."]
               [:p "Wenn du keinen Code angefordert hast, kannst du diese E-Mail einfach ignorieren."]]])})

;;; Pages ----------------------------------------------------------------------

(defn overview-page [{:keys [fewo/user]}]
  (render {:user user}
          [:section.intro
           [:h1 "Belegung"]
           [:p.lede "Hallo " (:name user) "!"]]))

(defn home
  "Sign-in when signed out; signed in, the calendar — or the page a mail link
  pointed to before the sign-in detour."
  [{:keys [session params] :as ctx}]
  (if-some [user (current-user ctx)]
    (if-some [next-path (:fewo/next session)]
      {:status 303 :headers {"location" next-path} :session (dissoc session :fewo/next)}
      (overview-page (assoc ctx :fewo/user user :fewo/config (config/from-ctx ctx))))
    (if (not-empty (:sent-to params))
      (enter-code-page ctx)
      (signin-page ctx))))

(defn robots [_]
  {:status 200 :headers {"content-type" "text/plain"} :body "User-agent: *\nDisallow: /\n"})

(def module
  {:routes [["/"            {:get home}]
            ["/robots.txt"  {:get robots}]]})

(defn allowed-emails
  "The sign-in allowlist: FEWO_EMAILS only. Approvers missing from it are a
  configuration error (logged by euporious.fewo.config), never let in."
  [ctx]
  (set (keys (:members (config/from-ctx ctx)))))

(def site
  {:id              :fewo
   :name            site-name
   :hosts           #{"family.bickels-ferienwohnungen.de"}
   :dev-hosts       #{"fewo.localhost"}
   :modules         [module]
   :auth            {:emails                allowed-emails
                     :recaptcha?            false
                     :code-minutes          code-minutes
                     :biff.auth/app-path    "/"
                     ;; the sign-in page is the home page, see `home`
                     :biff.auth/signin-page "/"}
   :email-templates {:signin-code signin-code-email}
   :on-error        on-error
   :headers         {"X-Robots-Tag"            "noindex, nofollow"
                     "Referrer-Policy"         "no-referrer"
                     "Content-Security-Policy" (str "default-src 'self'; img-src 'self'; "
                                                    "style-src 'self'; script-src 'none'; "
                                                    "font-src 'self'; form-action 'self'; "
                                                    "frame-ancestors 'none'; base-uri 'none'")}})
