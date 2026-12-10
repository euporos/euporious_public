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
            [clojure.tools.logging :as log]
            [com.biffweb.xtdb :as biff.xtdb]
            [euporious.email :as email]
            [euporious.fewo.calendar :as cal]
            [euporious.fewo.config :as config]
            [euporious.fewo.fmt :as fmt]
            [euporious.fewo.mail :as mail]
            [euporious.fewo.rules :as rules]
            [euporious.ui :as ui]
            [ring.middleware.anti-forgery :as csrf]
            [rum.core :as rum])
  (:import [java.time LocalDate]))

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
                  [:h1 (case status
                         404 "Diese Seite gibt es nicht."
                         403 "Das darfst du leider nicht."
                         "Da ist etwas schiefgegangen.")]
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
   "send-failed"   (str "Die E-Mail konnte nicht verschickt werden. Manchmal kommt sie trotzdem "
                        "noch an – schau in ein paar Minuten nach. Sonst versuch es in zwei "
                        "Minuten noch einmal.")
   "already-sent"  (str "Wir haben dir gerade eben schon einen Code geschickt. Die E-Mail kann "
                        "ein paar Minuten unterwegs sein – bitte nimm den Code daraus. Einen "
                        "neuen kannst du nach zwei Minuten anfordern.")
   "invalid-code"  (fn [{:keys [left]}]
                     (str "Der Code stimmt nicht. Es gilt immer nur der Code aus der "
                          "neuesten E-Mail."
                          (case left
                            "1" " Du hast noch einen Versuch."
                            "2" " Du hast noch zwei Versuche."
                            "")))
   "code-locked"   (str "Dreimal ein falscher Code – dieser Code ist jetzt gesperrt. Bitte "
                        "fordere unten einen neuen an und nimm den Code aus dieser neuen E-Mail.")
   "code-expired"  (str "Der Code ist abgelaufen (er gilt " code-minutes " Minuten). Bitte "
                        "fordere unten einen neuen an.")
   "no-code"       (str "Für diese Adresse gibt es gerade keinen gültigen Code. Bitte fordere "
                        "unten einen neuen an.")
   "not-signed-in" "Bitte melde dich zuerst an."})

(defn error-alert [{:keys [params]}]
  (when-some [error (:error params)]
    (let [msg (get error-messages error "Es ist ein Fehler aufgetreten.")]
      [:p.alert (if (fn? msg) (msg params) msg)])))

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
              "Er gilt " code-minutes " Minuten. Hast du mehrere E-Mails bekommen, "
              "gilt nur der Code aus der neuesten."]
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
                 "Gib ihn auf der Anmeldeseite ein. Er gilt " code-minutes " Minuten.\n"
                 "Hast du mehrere E-Mails bekommen, gilt nur der Code aus der neuesten.\n\n"
                 "Wenn du keinen Code angefordert hast, kannst du diese E-Mail einfach ignorieren.")
   :html    (rum/render-static-markup
             [:html
              [:body
               [:p "Hallo,"]
               [:p "hier ist dein Code für die Anmeldung bei der Ferienwohnung:"]
               [:p {:style {:font-size "2rem" :letter-spacing "0.15em" :font-weight "bold"}} code]
               [:p "Gib ihn auf der Anmeldeseite ein. Er gilt " code-minutes " Minuten. "
                "Hast du mehrere E-Mails bekommen, gilt nur der Code aus der neuesten."]
               [:p "Wenn du keinen Code angefordert hast, kannst du diese E-Mail einfach ignorieren."]]])})

;;; Stays in the database ------------------------------------------------------

(def apartment
  "Only one apartment for now; the key is kept on every stay for later."
  "familienwohnung")

(defn- q-node
  "Queries the XTDB node directly instead of Biff's pg-wire connection pool.
  `SELECT *` on a table whose documents gain attributes over time (a stay gets
  :stay/decided-by, :stay/mails, … later) changes the result type, and the
  pool's cached prepared statement then fails with \"cached plan must not
  change result type\" -- which also marks the pooled connection as broken."
  [ctx query]
  (biff.xtdb/q (dissoc ctx :biff.xtdb/connection-pool) query))

(defn all-stays [ctx]
  (q-node ctx {:select [:*] :from [:stay] :where [:= :stay/apartment apartment]}))

(defn get-stay [ctx id]
  (when-some [id (if (uuid? id) id (parse-uuid (str id)))]
    (first (q-node ctx {:select [:*] :from [:stay] :where [:= :xt/id id]}))))

(defn- assert-status
  "Write-time guard: the stay still has the status the decision was based on."
  [id status]
  [:sql "ASSERT EXISTS (SELECT 1 FROM stay WHERE _id = ? AND stay$status = ?)" [id status]])

(defn- assert-no-confirmed-overlap
  "Write-time guard: no other confirmed stay shares a night with [arrival, departure)."
  [id arrival departure]
  [:sql (str "ASSERT NOT EXISTS (SELECT 1 FROM stay WHERE stay$apartment = ? "
             "AND stay$status = 'confirmed' AND _id <> ? "
             "AND stay$arrival < ? AND stay$departure > ?)")
   [apartment id departure arrival]])

(defn- execute!
  "Runs `tx` synchronously. Returns :ok, or :conflict when one of the ASSERTs
  failed (someone else changed the calendar in the meantime)."
  [ctx tx]
  (try
    (biff.xtdb/execute-tx ctx tx)
    :ok
    (catch Exception e
      (if (= :xtdb/assert-failed (:xtdb.error/code (ex-data e)))
        :conflict
        (throw e)))))

(defn- now [] (java.time.ZonedDateTime/now rules/berlin))

(def auto-decline-note "Der Zeitraum ist inzwischen für einen anderen Aufenthalt bestätigt.")

(defn- decline-ops
  "Declines the overlapping pending requests in the same transaction as a
  confirmation."
  [to-decline user at]
  (mapcat (fn [{:keys [xt/id]}]
            [(assert-status id "requested")
             [:patch-docs :stay {:xt/id              id
                                 :stay/status        "declined"
                                 :stay/decided-by    (:id user)
                                 :stay/decided-at    at
                                 :stay/decision-note auto-decline-note}]])
          to-decline))

;;; Small view helpers ---------------------------------------------------------

(defn stay-url [stay] (str "/aufenthalt/" (:xt/id stay)))

(defn status-badge [stay]
  [:span {:class (str "badge " (:stay/status stay))} (fmt/status stay)])

(defn stay-line
  "One stay in a list: dates, who, people, status."
  [stay & {:keys [who?]}]
  [:li
   [:a {:href (stay-url stay)}
    [:span.when (fmt/span stay)]
    (when who? [:span.who (:stay/requester-name stay)])
    [:span.people (fmt/people (:stay/guests stay))]
    (status-badge stay)]])

(defn stay-list [stays & opts]
  [:ul.stays (for [s stays] (apply stay-line s opts))])

(def error-texts
  {:dates-missing       "Bitte Anreise und Abreise angeben."
   :departure-not-after "Die Abreise muss nach der Anreise liegen."
   :arrival-in-past     "Die Anreise liegt in der Vergangenheit."
   :guests              "Bitte die Anzahl der Personen angeben (1 bis 50)."
   :guest-names         "Bitte die Namen der Gäste angeben."
   :for-email           "Die E-Mail-Adresse der anderen Person sieht nicht richtig aus."
   :overlaps-confirmed  "In diesem Zeitraum ist die Wohnung schon fest belegt."
   :conflict            "Inzwischen hat sich die Belegung geändert. Bitte prüfe die Angaben noch einmal."
   :mail                "Die E-Mails konnten wieder nicht verschickt werden. Bitte später noch einmal versuchen."})

;;; Overview ---------------------------------------------------------------------

(def calendar-months 12)

(defn overview-page [{:keys [fewo/user] :as ctx}]
  (let [today  (rules/today)
        stays  (all-stays ctx)
        mine   (->> stays
                    (filter #(contains? (rules/roles (dissoc user :approver?) %) :requester))
                    (remove #(.isBefore ^LocalDate (:stay/departure %) today))
                    (sort-by :stay/arrival))
        open   (->> stays
                    (filter #(= "requested" (:stay/status %)))
                    (sort-by :stay/arrival))]
    (render {:user user}
            [:section.intro
             [:h1 "Belegung"]
             [:p.lede "Hallo " (:name user) "! Hier siehst du, wann die Wohnung belegt "
              "oder angefragt ist. Ein Klick auf einen Aufenthalt zeigt die Einzelheiten."]
             [:p [:a.button {:href "/anfrage"} "Aufenthalt anfragen"]]]
            (cal/legend)
            (cal/calendar stays today calendar-months)
            (when (:approver? user)
              [:section
               [:h2 "Offene Anfragen"]
               (if (seq open)
                 (stay-list open :who? true)
                 [:p.hint "Keine offenen Anfragen."])])
            [:section
             [:h2 "Meine Anfragen"]
             (if (seq mine)
               (stay-list mine)
               [:p.hint "Du hast noch nichts angefragt."])])))

;;; Request form ---------------------------------------------------------------

(defn- trimmed [s] (some-> s str/trim not-empty))

(defn- parse-date [s]
  (try (some-> (trimmed s) LocalDate/parse) (catch Exception _ nil)))

(defn parse-request
  "Form params -> a new stay (not yet saved) plus form-level errors. Every new
  stay is a request, also an approver's own: approvers confirm it on the stay
  page like any other. Approvers can enter a request for someone else
  (`for-name`, optional `for-email`)."
  [params user]
  (let [for-name   (when (:approver? user) (trimmed (:for-name params)))
        for-email  (some-> (when for-name (trimmed (:for-email params))) str/lower-case)
        guests     (some-> (trimmed (:guests params)) parse-long)
        at         (now)
        stay       {:xt/id               (random-uuid)
                            :stay/apartment      apartment
                            :stay/arrival        (parse-date (:arrival params))
                            :stay/departure      (parse-date (:departure params))
                            :stay/guests         guests
                            :stay/guest-names    (trimmed (:guest-names params))
                            :stay/note           (trimmed (:note params))
                            :stay/status         "requested"
                            :stay/requester-name (or for-name (:name user))
                            :stay/requester-email (if for-name for-email (:email user))
                            :stay/requester-user (when-not for-name (:id user))
                            :stay/source         "family"
                            :stay/created-at     at
                            :stay/created-by     (:id user)}]
    {:stay   (into {} (remove (comp nil? val)) stay)
     :errors (cond-> []
               (and guests (> guests 50))            (conj :guests)
               (nil? (:stay/guest-names stay))       (conj :guest-names)
               (and for-email (not (re-matches #"[^@\s]+@[^@\s]+\.[^@\s]+" for-email)))
               (conj :for-email))}))

(defn- field [id label input & [hint]]
  [:div.field
   [:label {:for id} label]
   input
   (when hint [:p.hint hint])])

(defn request-page
  "The form; after a submit also its errors, or the overlap warning with a
  second button to send the request anyway."
  [{:keys [fewo/user params] :as ctx} & {:keys [errors blocking warnings]}]
  (let [today     (rules/today)
        approver? (:approver? user)
        v         #(get params % "")]
    (render {:user user :title "Anfrage"}
            [:section.intro
             [:h1 "Aufenthalt anfragen"]
             [:p.lede (if approver?
                        (str "Auch deine eigenen Anfragen sind erst einmal nur angefragt. "
                             "Bestätigen kannst du sie danach selbst, auf der Seite des Aufenthalts.")
                        (str "Die Anfrage geht an die Freigabe. Sobald sie bestätigt ist, "
                             "bekommst du eine E-Mail."))]]
            (when (seq errors)
              [:div.alert
               [:strong "Das passt so noch nicht:"]
               [:ul (for [e errors] [:li (error-texts e)])]
               (when (seq blocking)
                 [:ul (for [s blocking]
                        [:li [:a {:href (stay-url s)} (:stay/requester-name s) ": " (fmt/span s)]])])])
            (when (seq warnings)
              [:div.warn
               [:strong "Für diesen Zeitraum gibt es schon "
                (if (= 1 (count warnings)) "eine offene Anfrage" "offene Anfragen") ":"]
               [:ul (for [s warnings]
                      [:li [:a {:href (stay-url s)} (:stay/requester-name s) ": " (fmt/span s)]])]
               [:p "Du kannst trotzdem anfragen – beim Bestätigen wird dann entschieden, "
                "welcher Aufenthalt stattfindet."]])
            (form {:action "/anfrage" :class "request"
                   :hidden (when (seq warnings) {:ack "1"})}
              [:div.row
               (field "arrival" "Anreise"
                      [:input#arrival {:type "date" :name "arrival" :required true
                                       :min (str today) :value (v :arrival)}])
               (field "departure" "Abreise"
                      [:input#departure {:type "date" :name "departure" :required true
                                         :min (str (.plusDays today 1)) :value (v :departure)}])
               (field "guests" "Personen"
                      [:input#guests {:type "number" :name "guests" :required true
                                      :min 1 :max 50 :inputmode "numeric" :value (v :guests)}])]
              (field "guest-names" "Wer kommt?"
                     [:input#guest-names {:type "text" :name "guest-names" :required true
                                          :maxlength 2000 :value (v :guest-names)
                                          :placeholder "z. B. Anna, Ben und die beiden Kinder"}])
              (field "note" "Notiz (freiwillig)"
                     [:textarea#note {:name "note" :maxlength 4000} (v :note)])
              (when approver?
                [:fieldset
                 [:legend "Für jemand anderen anfragen (freiwillig)"]
                 (field "for-name" "Name"
                        [:input#for-name {:type "text" :name "for-name" :maxlength 200
                                          :value (v :for-name)}]
                        "Leer lassen, wenn du selbst kommst.")
                 (field "for-email" "E-Mail-Adresse (freiwillig)"
                        [:input#for-email {:type "email" :name "for-email" :value (v :for-email)}]
                        "Nur wenn die Person über den Aufenthalt Bescheid bekommen soll.")])
              [:div.actions
               [:button.primary {:type "submit"}
                (if (seq warnings) "Trotzdem anfragen" "Anfrage senden")]
               [:a {:href "/"} "Abbrechen"]])
            [:section
             [:h2 "Zur Orientierung: die Belegung"]
             (cal/legend)
             (cal/calendar (all-stays ctx) today calendar-months)])))

(defn create-stay!
  "Saves a new request. Returns :ok, or :conflict when a confirmed stay
  appeared on these dates in the meantime."
  [ctx {:keys [xt/id stay/arrival stay/departure] :as stay}]
  (execute! ctx [(assert-no-confirmed-overlap id arrival departure)
                 [:put-docs :stay stay]]))

(defn user-name
  "Display name of a user id (for the audit lines and mails)."
  [ctx uid]
  (when uid
    (when-some [email (user-email ctx uid)]
      (or (config/member-name (config/from-ctx ctx) email) email))))

(defn send-mails!
  "Sends the [kind to] mails for `stay`, then records every attempt on the stay
  (:stay/mails). The state change is already saved when this runs, so a
  failed mail never loses it: it is logged, shown on the stay page, and an
  approver can send it again."
  [{:keys [euporious/base-url] :as ctx} stay pairs & {:keys [actor]}]
  (when (seq pairs)
    (let [cfg      (config/from-ctx ctx)
          overlaps (delay (rules/request-warnings stay (all-stays ctx)))
          entries  (vec (for [[kind to] pairs]
                          (let [m  (mail/render kind stay
                                                {:url      (when (config/member? cfg to)
                                                             (str base-url (stay-url stay)))
                                                 :overlaps (when (= "request" kind) @overlaps)
                                                 :actor    actor})
                                ok (try
                                     (boolean (email/send-email ctx (assoc m :to to)))
                                     (catch Exception e
                                       (log/error e "fewo: sending failed")
                                       false))]
                            (when-not ok
                              (log/error "fewo: mail" kind "to" to "for stay" (:xt/id stay) "failed"))
                            {:kind kind :to to :ok ok :at (now)})))]
      (try
        (let [current (get-stay ctx (:xt/id stay))]
          (biff.xtdb/execute-tx ctx [[:patch-docs :stay
                                      {:xt/id      (:xt/id stay)
                                       :stay/mails (into (vec (:stay/mails current)) entries)}]]))
        (catch Exception e
          (log/error e "fewo: could not record the mails on stay" (:xt/id stay))))
      entries)))

(defn notify!
  "The mails for `event` on the stay with `id` (re-read, so the texts show
  what was saved). `declined`: requests declined in the same step, each gets
  its own mail."
  [{:keys [fewo/user] :as ctx} event id & [declined]]
  (let [cfg (config/from-ctx ctx)]
    (when-some [stay (get-stay ctx id)]
      (send-mails! ctx stay (mail/plan event stay cfg (:email user)) :actor (:name user)))
    (doseq [{:keys [xt/id]} declined
            :let [stay (get-stay ctx id)]]
      (send-mails! ctx stay (mail/plan :declined stay cfg (:email user)) :actor (:name user)))))

(defn after-create! [ctx stay]
  (notify! ctx :requested (:xt/id stay)))

(defn submit-request [{:keys [fewo/user params] :as ctx}]
  (let [{:keys [stay errors]} (parse-request params user)
        stays    (all-stays ctx)
        errors   (into errors (rules/request-errors stay stays (rules/today)))
        warnings (rules/request-warnings stay stays)]
    (cond
      (seq errors)
      (-> (request-page ctx :errors errors
                        :blocking (when (some #{:overlaps-confirmed} errors)
                                    (rules/others-overlapping stay stays "confirmed")))
          (assoc :status 422))

      (and (seq warnings) (not= "1" (:ack params)))
      (request-page ctx :warnings warnings)

      :else
      (if (= :conflict (create-stay! ctx stay))
        (-> (request-page ctx :errors [:conflict]) (assoc :status 409))
        (do (after-create! ctx stay)
            {:status  303
             :headers {"location" (str (stay-url stay) "?ok="
                                       (if (:approver? user) "angefragt-freigabe" "angefragt"))}})))))

;;; Stay page ----------------------------------------------------------------------

(def ok-texts
  {"angefragt"   "Deine Anfrage ist eingegangen. Die Freigabe bekommt eine E-Mail."
   "angefragt-freigabe" "Die Anfrage ist eingetragen. Bestätigen kannst du sie unten."
   "bestaetigt"  "Der Aufenthalt ist bestätigt."
   "abgelehnt"   "Die Anfrage ist abgelehnt."
   "storniert"   "Der Aufenthalt ist storniert."
   "zurueckgezogen" "Die Anfrage ist zurückgezogen."
   "gesendet"    "Die E-Mails sind noch einmal verschickt."})

(defn- stay-ref [s]
  [:a {:href (stay-url s)} (:stay/requester-name s) ": " (fmt/span s)])

(defn approver-panel
  "Confirm (declining overlapping requests in the same step) or decline."
  [stay stays]
  (let [{:keys [error to-decline]} (rules/confirm-check stay stays)
        action (fn [verb] (str (stay-url stay) "/" verb))]
    [:section.panel
     [:h2 "Entscheiden"]
     (if error
       [:p.hint "Bestätigen geht erst, wenn der Zeitraum frei ist (siehe oben). "
        "Ablehnen ist jederzeit möglich."]
       (form {:action (action "bestaetigen")}
         (when (seq to-decline)
           [:div.warn
            [:strong "Beim Bestätigen werden diese überschneidenden Anfragen abgelehnt:"]
            [:ul (for [s to-decline] [:li (stay-ref s)])]
            [:p "Die Anfragenden bekommen jeweils eine E-Mail."]])
         [:label {:for "confirm-note"} "Nachricht an " (:stay/requester-name stay) " (freiwillig)"]
         [:textarea#confirm-note {:name "note" :maxlength 4000}]
         [:div.buttons
          [:button.primary {:type "submit"}
           (if (seq to-decline)
             (str "Bestätigen und " (count to-decline)
                  (if (= 1 (count to-decline)) " Anfrage" " Anfragen") " ablehnen")
             "Bestätigen")]]))
     (form {:action (action "ablehnen")}
       [:label {:for "decline-note"} "Begründung für die Ablehnung (freiwillig)"]
       [:textarea#decline-note {:name "note" :maxlength 4000}]
       [:div.buttons [:button.danger {:type "submit"} "Ablehnen"]])]))

(defn failed-mails-panel
  "Mails whose last attempt failed; approvers can send them again."
  [stay roles]
  (when-some [failed (seq (mail/failed stay))]
    (when (seq roles)
      [:div.alert
       [:strong "Diese E-Mails konnten nicht verschickt werden:"]
       [:ul (for [[kind to] failed] [:li (mail/kind-label kind) " an " to])]
       (if (contains? roles :approver)
         (form {:action (str (stay-url stay) "/erneut-senden")}
           [:button.secondary {:type "submit"} "Noch einmal senden"])
         [:p "Die Freigabe sieht das hier auch und kann sie noch einmal senden."])])))

(defn cancel-panel
  "Withdraw a pending request, or cancel a confirmed stay. There is no edit: a
  date change is a cancellation plus a new request."
  [ctx stay actions]
  (let [withdraw? (contains? actions :withdraw)
        notified  (str/join ", " (:notify-names (config/from-ctx ctx)))]
    [:section.panel
     [:h2 (if withdraw? "Anfrage zurückziehen" "Aufenthalt stornieren")]
     [:p.hint (if withdraw?
                "Die Freigabe bekommt Bescheid."
                (str "Die Freigabe, die anfragende Person"
                     (when (seq notified) (str " und " notified)) " bekommen Bescheid."))
      " Andere Daten? Dann " (if withdraw? "zieh die Anfrage zurück" "storniere den Aufenthalt")
      " und stell eine " [:a {:href "/anfrage"} "neue Anfrage"] "."]
     (form {:action (str (stay-url stay) "/stornieren")}
       [:div.buttons
        [:button.danger {:type "submit"}
         (if withdraw? "Anfrage zurückziehen" "Aufenthalt stornieren")]])]))

(defn stay-actions
  "The action forms the signed-in user may use on `stay`."
  [ctx stay roles stays]
  (let [actions (rules/actions stay roles)]
    [:<>
     (failed-mails-panel stay roles)
     (when (some #{:confirm :decline} actions)
       (approver-panel stay stays))
     (when (some #{:withdraw :cancel} actions)
       (cancel-panel ctx stay actions))]))

(defn stay-page [{:keys [fewo/user path-params params] :as ctx}]
  (if-some [stay (get-stay ctx (:id path-params))]
    (let [stays     (all-stays ctx)
          roles     (rules/roles user stay)
          requested (= "requested" (:stay/status stay))
          confirmed-overlaps (when requested (rules/others-overlapping stay stays "confirmed"))
          pending-overlaps   (when (rules/active? stay) (rules/others-overlapping stay stays "requested"))]
      (render {:user user :title "Aufenthalt"}
              [:nav.crumbs [:a {:href "/"} "← Zum Kalender"]]
              (when-some [ok (ok-texts (:ok params))] [:p.ok ok])
              (when-some [e (error-texts (keyword (:error params)))] [:p.alert e])
              [:section.stay
               [:h1 (:stay/requester-name stay) " " (status-badge stay)]
               [:dl
                [:dt "Zeitraum"] [:dd (fmt/span stay)]
                [:dt "Personen"] [:dd (fmt/people (:stay/guests stay))]
                [:dt "Wer kommt"] [:dd (:stay/guest-names stay)]
                (when-some [note (:stay/note stay)]
                  [:<> [:dt "Notiz"] [:dd.note note]])
                [:dt "Eingetragen"]
                [:dd (fmt/date-time (:stay/created-at stay))
                 (when-some [n (user-name ctx (:stay/created-by stay))]
                   (when (not= n (:stay/requester-name stay)) (str " von " n)))]
                (when-some [at (:stay/decided-at stay)]
                  [:<> [:dt (if (= "declined" (:stay/status stay)) "Abgelehnt" "Bestätigt")]
                   [:dd (fmt/date-time at)
                    (when-some [n (user-name ctx (:stay/decided-by stay))] (str " von " n))]])
                (when-some [note (:stay/decision-note stay)]
                  [:<> [:dt "Anmerkung"] [:dd.note note]])
                (when-some [at (:stay/cancelled-at stay)]
                  [:<> [:dt (fmt/status stay)]
                   [:dd (fmt/date-time at)
                    (when-some [n (user-name ctx (:stay/cancelled-by stay))] (str " von " n))]])]]
              (when (seq confirmed-overlaps)
                [:div.alert
                 [:strong "Dieser Zeitraum überschneidet sich mit einem bestätigten Aufenthalt "
                  "und kann so nicht bestätigt werden:"]
                 [:ul (for [s confirmed-overlaps]
                        [:li [:a {:href (stay-url s)} (:stay/requester-name s) ": " (fmt/span s)]])]])
              (when (seq pending-overlaps)
                [:div.warn
                 [:strong "Überschneidet sich mit "
                  (if (= 1 (count pending-overlaps)) "einer offenen Anfrage" "offenen Anfragen") ":"]
                 [:ul (for [s pending-overlaps]
                        [:li [:a {:href (stay-url s)} (:stay/requester-name s) ": " (fmt/span s)]])]])
              (stay-actions ctx stay roles stays)))
    (on-error (assoc ctx :status 404))))

;;; Decisions ----------------------------------------------------------------------

(defn after-decision!
  "The notification mails after a status change. `event` is :confirmed,
  :declined, :withdrawn or :cancelled."
  [ctx event stay declined]
  (notify! ctx event (:xt/id stay) declined))

(defn- back-to [stay query]
  {:status 303 :headers {"location" (str (stay-url stay) "?" query)}})

(defn- forbidden [ctx]
  (on-error (assoc ctx :status 403)))

(defn with-stay
  "Loads the stay of the route, 404 if there is none; calls (f stay roles)."
  [{:keys [fewo/user path-params] :as ctx} f]
  (if-some [stay (get-stay ctx (:id path-params))]
    (f stay (rules/roles user stay))
    (on-error (assoc ctx :status 404))))

(defn confirm!
  "Confirms `stay` and declines the pending requests overlapping it, in one
  transaction guarded by ASSERTs (re-checked at write time, not only when the
  page was rendered). Returns {:result :ok|:conflict|<rules error>, :declined}."
  [ctx {:keys [xt/id stay/arrival stay/departure] :as stay} user note]
  (let [stays (all-stays ctx)
        {:keys [error to-decline]} (rules/confirm-check stay stays)
        at    (now)]
    (if error
      {:result error}
      {:result   (execute! ctx (concat [(assert-status id "requested")
                                        (assert-no-confirmed-overlap id arrival departure)
                                        [:patch-docs :stay
                                         (cond-> {:xt/id           id
                                                  :stay/status     "confirmed"
                                                  :stay/decided-by (:id user)
                                                  :stay/decided-at at}
                                           note (assoc :stay/decision-note note))]]
                                       (decline-ops to-decline user at)))
       :declined to-decline})))

(defn confirm [{:keys [fewo/user params] :as ctx}]
  (with-stay ctx
    (fn [stay roles]
      (if-not (rules/may-transition? stay "confirmed" roles)
        (forbidden ctx)
        (let [{:keys [result declined]} (confirm! ctx stay user (trimmed (:note params)))]
          (case result
            :ok (do (after-decision! ctx :confirmed (get-stay ctx (:xt/id stay)) declined)
                    (back-to stay "ok=bestaetigt"))
            :overlaps-confirmed (back-to stay "error=overlaps-confirmed")
            (back-to stay "error=conflict")))))))

(defn set-status!
  "requested -> declined/cancelled or confirmed -> cancelled, guarded by an
  ASSERT on the status the decision was based on."
  [ctx {:keys [xt/id stay/status]} to user note]
  (let [at (now)]
    (execute! ctx [(assert-status id status)
                   [:patch-docs :stay
                    (cond-> {:xt/id id :stay/status to}
                      (= "declined" to)  (assoc :stay/decided-by (:id user) :stay/decided-at at)
                      (= "cancelled" to) (assoc :stay/cancelled-by (:id user) :stay/cancelled-at at)
                      note               (assoc :stay/decision-note note))]])))

(defn decline [{:keys [fewo/user params] :as ctx}]
  (with-stay ctx
    (fn [stay roles]
      (if-not (rules/may-transition? stay "declined" roles)
        (forbidden ctx)
        (if (= :ok (set-status! ctx stay "declined" user (trimmed (:note params))))
          (do (after-decision! ctx :declined (get-stay ctx (:xt/id stay)) nil)
              (back-to stay "ok=abgelehnt"))
          (back-to stay "error=conflict"))))))

(defn cancel
  "Withdraws a pending request or cancels a confirmed stay (requester or
  approver)."
  [{:keys [fewo/user] :as ctx}]
  (with-stay ctx
    (fn [stay roles]
      (if-not (rules/may-transition? stay "cancelled" roles)
        (forbidden ctx)
        (let [withdraw? (= "requested" (:stay/status stay))]
          (if (= :ok (set-status! ctx stay "cancelled" user nil))
            (do (after-decision! ctx (if withdraw? :withdrawn :cancelled) stay nil)
                (back-to stay (if withdraw? "ok=zurueckgezogen" "ok=storniert")))
            (back-to stay "error=conflict")))))))

(defn resend [ctx]
  (with-stay ctx
    (fn [stay roles]
      (if-not (contains? roles :approver)
        (forbidden ctx)
        (let [actor   (user-name ctx (or (:stay/cancelled-by stay) (:stay/decided-by stay)))
              entries (send-mails! ctx stay (mail/failed stay) :actor actor)]
          (back-to stay (if (every? :ok entries) "ok=gesendet" "error=mail")))))))

;;; Routes -----------------------------------------------------------------------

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
            ["/robots.txt"  {:get robots}]
            ["" {:middleware [wrap-signed-in]}
             ["/anfrage"        {:get request-page :post submit-request}]
             ["/aufenthalt/:id" {:get stay-page}]
             ["/aufenthalt/:id/bestaetigen" {:post confirm}]
             ["/aufenthalt/:id/ablehnen"    {:post decline}]
             ["/aufenthalt/:id/stornieren"  {:post cancel}]
             ["/aufenthalt/:id/erneut-senden" {:post resend}]]]})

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
   ;; own sender (FEWO_SMTP_USER/FEWO_SMTP_PASS), see euporious.email/site-account
   :smtp            {:user :fewo/smtp-user :pass :fewo/smtp-pass}
   :on-error        on-error
   :headers         {"X-Robots-Tag"            "noindex, nofollow"
                     "Referrer-Policy"         "no-referrer"
                     "Content-Security-Policy" (str "default-src 'self'; img-src 'self'; "
                                                    "style-src 'self'; script-src 'none'; "
                                                    "font-src 'self'; form-action 'self'; "
                                                    "frame-ancestors 'none'; base-uri 'none'")}})
