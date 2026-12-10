(ns euporious.home
  "The sign-in page in the shared ui frame, for sites whose sign-in is
  restricted to an allowlist (the OTS site: admin only). One page for both
  steps: the address form, and the code form once Biff redirects back with
  ?sent-to=<email>. The forms post to biff.authenticate's routes."
  (:require [euporious.auth :as auth]
            [euporious.lib :as lib]
            [euporious.settings :as settings]
            [euporious.ui :as ui]))

(def recaptcha-disclosure
  [:div {:style {:font-size "0.75rem" :line-height "1rem" :color "#4b5563"}}
   "Diese Seite ist durch reCAPTCHA geschützt. Es gelten die "
   [:a {:href "https://policies.google.com/privacy" :target "_blank"
        :style {:text-decoration "underline"}}
    "Datenschutzerklärung"]
   " und die "
   [:a {:href "https://policies.google.com/terms" :target "_blank"
        :style {:text-decoration "underline"}}
    "Nutzungsbedingungen"]
   " von Google."])

(defn- recaptcha-callback
  "The function reCAPTCHA (v2 invisible) calls with the token: submits the form."
  [fn-name form-id]
  [:script
   {:dangerouslySetInnerHTML
    {:__html (str "function " fn-name "(token) { "
                  "document.getElementById('" form-id "').submit();"
                  "}")}}])

(defn- recaptcha-button-attrs [{:keys [biff.auth/recaptcha-site-key] :as ctx} callback]
  (merge (when (auth/recaptcha-configured? ctx)
           {:data-sitekey recaptcha-site-key
            :data-callback callback})
         {:type "submit"}))

(def error-messages
  {"captcha"       (str "Der reCAPTCHA-Test ist fehlgeschlagen. Versuchen Sie es erneut "
                        "und stellen Sie sicher, dass Sie keine Skripte von Google blockieren.")
   "invalid-email" "Ungültige E-Mail-Adresse. Versuchen Sie es mit einer anderen Adresse."
   "send-failed"   (str "Wir konnten keine E-Mail an diese Adresse senden. "
                        "Falls das Problem weiterhin besteht, versuchen Sie eine andere Adresse.")
   "invalid-code"  "Der Code stimmt nicht. Es gilt nur der Code aus der neuesten E-Mail."
   "already-sent"  (str "Ein Code wurde gerade eben schon verschickt. Bitte nehmen Sie den Code "
                        "aus dieser E-Mail; einen neuen gibt es nach zwei Minuten.")
   "code-locked"   "Dreimal ein falscher Code – der Code ist gesperrt. Bitte fordern Sie einen neuen an."
   "code-expired"  "Der Code ist abgelaufen. Bitte fordern Sie einen neuen an."
   "no-code"       "Für diese Adresse gibt es keinen gültigen Code. Bitte fordern Sie einen neuen an."
   "not-signed-in" "Sie müssen angemeldet sein, um diese Seite anzusehen."})

(defn- error-alert [{:keys [params]}]
  (when-some [error (:error params)]
    [:<>
     [:.h-1]
     [:.alert.alert-error
      [:span (get error-messages error "Es ist ein Fehler aufgetreten.")]]]))

(defn- email-form [ctx]
  (lib/form
   {:action "/_biff/auth/send-code"
    :id "signin"}
   (recaptcha-callback "submitSignin" "signin")
   [:h2.text-2xl.font-bold "Anmelden bei " settings/app-name]
   [:.h-3]
   [:.flex
    [:input#email.input.input-bordered {:name "email"
                                        :type "email"
                                        :autocomplete "email"
                                        :placeholder "E-Mail-Adresse eingeben"}]
    [:.w-3]
    [:button.btn.btn-primary.g-recaptcha
     (recaptcha-button-attrs ctx "submitSignin")
     "Anmelden"]]
   (error-alert ctx)
   [:.h-3]
   (when (auth/recaptcha-configured? ctx)
     recaptcha-disclosure)))

(defn- code-form [ctx email]
  [:<>
   (lib/form
    {:action "/_biff/auth/verify-code"
     :id "code-form"
     :hidden {:email email}}
    [:div [:label {:for "code"} "Geben Sie den 6-stelligen Code ein, den wir an "
           [:span.font-bold email] " gesendet haben"]]
    [:.h-1]
    [:.flex
     [:input#code.input.input-bordered {:name "code" :type "text" :inputmode "numeric"
                                        :autocomplete "one-time-code" :autofocus true}]
     [:.w-3]
     [:button.btn.btn-primary {:type "submit"} "Anmelden"]])
   (error-alert ctx)
   [:.h-3]
   (lib/form
    {:action "/_biff/auth/send-code"
     :id "signin"
     :hidden {:email email}}
    (recaptcha-callback "submitSignin" "signin")
    [:button.link.g-recaptcha
     (recaptcha-button-attrs ctx "submitSignin")
     "Weiteren Code senden"])])

(defn signin-page [{:keys [params] :as ctx}]
  (ui/page
   (assoc ctx ::ui/recaptcha (auth/recaptcha-configured? ctx))
   (if-some [email (not-empty (:sent-to params))]
     (code-form ctx email)
     (email-form ctx))))

(def module
  {:routes [["/signin" {:get signin-page}]]})
