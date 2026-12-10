(ns euporious.fewo.mail
  "Notification mails of the booking site (pure: who gets which mail, and its
  German text). Sending and bookkeeping are in euporious.fewo.

  Kinds:
    request           new request            -> approvers
    confirmed         confirmation           -> requester
    confirmed-notify  confirmation           -> FEWO_NOTIFY (Sabine)
    declined          declined request       -> requester
    cancelled         confirmed stay cancelled -> FEWO_NOTIFY, approvers, requester
    withdrawn         pending request withdrawn -> approvers

    copy-<event>      a copy of every event    -> FEWO_COPY_ALL

  Nobody gets a mail about their own action (the actor is left out), except
  the FEWO_NOTIFY recipients (told about every confirmation and cancellation,
  whoever made it) and FEWO_COPY_ALL (told about everything). Each address
  gets at most one mail per event; FEWO_NOTIFY never gets requests,
  declines or withdrawals."
  (:require [clojure.string :as str]
            [euporious.fewo.fmt :as fmt]))

(defn plan
  "[[kind to] ...] for an `event` (:requested :confirmed :declined :withdrawn
  :cancelled) on `stay`. `cfg` is the parsed site config, `actor` the address
  of whoever caused the event."
  [event stay {:keys [approvers notify copy-all]} actor]
  (let [requester (some-> (:stay/requester-email stay) not-empty)
        approvers (sort approvers)
        others    (fn [tos] (remove #(= actor %) tos))
        mails     (case event
                    :requested (for [to (others approvers)] ["request" to])
                    :confirmed (concat (for [to (others (when requester [requester]))] ["confirmed" to])
                                       (for [to notify] ["confirmed-notify" to]))
                    :declined  (for [to (others (when requester [requester]))] ["declined" to])
                    :withdrawn (for [to (others approvers)] ["withdrawn" to])
                    :cancelled (for [to (concat notify
                                                (others (concat approvers (when requester [requester]))))]
                                 ["cancelled" to]))
        copies    (for [to copy-all] [(str "copy-" (name event)) to])]
    ;; one mail per address, first kind wins (notify before approver/requester
    ;; before copy)
    (->> (concat mails copies)
         (reduce (fn [[seen acc] [_ to :as m]]
                   (if (seen to) [seen acc] [(conj seen to) (conj acc m)]))
                 [#{} []])
         second)))

(defn failed
  "The [kind to] pairs whose latest attempt failed."
  [stay]
  (->> (:stay/mails stay)
       (reduce (fn [latest {:keys [kind to] :as m}] (assoc latest [kind to] m)) {})
       (keep (fn [[k {:keys [ok]}]] (when-not ok k)))
       sort
       vec))

(def kind-label
  {"request"          "Anfrage an die Freigabe"
   "confirmed"        "Bestätigung an die anfragende Person"
   "confirmed-notify" "Belegungsmeldung"
   "declined"         "Ablehnung"
   "cancelled"        "Stornierung"
   "withdrawn"        "Rücknahme der Anfrage"
   "copy-requested"   "Kopie: neue Anfrage"
   "copy-confirmed"   "Kopie: Bestätigung"
   "copy-declined"    "Kopie: Ablehnung"
   "copy-withdrawn"   "Kopie: Rücknahme"
   "copy-cancelled"   "Kopie: Stornierung"})

;;; Texts ------------------------------------------------------------------------

(defn- subject-span
  "12.03.–14.03.2027"
  [{:stay/keys [arrival departure]}]
  (str (fmt/short-date arrival) "–" (fmt/short-date departure) (.getYear departure)))

(defn- details [stay & {:keys [requester? note?] :or {note? true}}]
  (str "Zeitraum:  " (fmt/span stay) "\n"
       "Personen:  " (:stay/guests stay) "\n"
       "Wer kommt: " (:stay/guest-names stay) "\n"
       (when requester? (str "Angefragt von: " (:stay/requester-name stay) "\n"))
       (when-some [note (when note? (:stay/note stay))] (str "Notiz:     " note "\n"))))

(defn- link-line [url]
  (when url (str "\nZum Aufenthalt:\n" url "\n")))

(def ^:private footer
  "\n-- \nDiese E-Mail kommt automatisch von der Belegungsseite der Ferienwohnung.")

(defn render
  "{:subject :text} for one mail. `opts`:
    :url       absolute link to the stay page (nil for recipients without login)
    :overlaps  pending requests overlapping the stay (for `request`)
    :actor     name of who cancelled or withdrew"
  [kind stay {:keys [url overlaps actor] :as opts}]
  (let [who  (:stay/requester-name stay)
        span (subject-span stay)
        hi   (fn [name] (str "Hallo" (when name (str " " name)) ",\n\n"))]
    (case kind
      "request"
      {:subject (str "Neue Anfrage: " who ", " span)
       :text    (str (hi nil)
                     who " fragt die Ferienwohnung an:\n\n"
                     (details stay)
                     (when (seq overlaps)
                       (str "\nAchtung, für diesen Zeitraum gibt es schon "
                            (if (= 1 (count overlaps)) "eine offene Anfrage" "offene Anfragen") ":\n"
                            (str/join (for [o overlaps]
                                        (str "- " (:stay/requester-name o) ": " (fmt/span o) "\n")))))
                     "\nBestätigen oder ablehnen kannst du auf der Seite des Aufenthalts "
                     "(erst dort, nicht schon mit dem Link):\n"
                     url "\n"
                     footer)}

      "confirmed"
      {:subject (str "Bestätigt: Ferienwohnung " span)
       :text    (str (hi who)
                     "dein Aufenthalt in der Ferienwohnung ist bestätigt:\n\n"
                     (details stay)
                     (when-some [note (:stay/decision-note stay)]
                       (str "\nNachricht dazu: " note "\n"))
                     (link-line url)
                     "\nEine schöne Zeit!\n"
                     footer)}

      "confirmed-notify"
      {:subject (str "Familienwohnung belegt: " span)
       :text    (str (hi nil)
                     "für die Familienwohnung ist ein Aufenthalt bestätigt:\n\n"
                     "Anreise:   " (fmt/date (:stay/arrival stay)) "\n"
                     "Abreise:   " (fmt/date (:stay/departure stay)) "\n"
                     "Personen:  " (:stay/guests stay) "\n"
                     "Namen:     " (:stay/guest-names stay) "\n"
                     "Angefragt von: " who "\n"
                     footer)}

      "declined"
      {:subject (str "Abgelehnt: Anfrage Ferienwohnung " span)
       :text    (str (hi who)
                     "deine Anfrage für die Ferienwohnung kann leider nicht bestätigt werden:\n\n"
                     (details stay)
                     (when-some [note (:stay/decision-note stay)]
                       (str "\nBegründung: " note "\n"))
                     (link-line url)
                     footer)}

      "cancelled"
      {:subject (str "Storniert: Ferienwohnung " span)
       :text    (str (hi nil)
                     "der bestätigte Aufenthalt von " who " ist storniert"
                     (when (and actor (not= actor who)) (str " (von " actor ")")) ":\n\n"
                     ;; also goes to FEWO_NOTIFY: no family-internal note
                     (details stay :note? false)
                     "\nDie Wohnung ist in diesem Zeitraum wieder frei.\n"
                     (link-line url)
                     footer)}

      ;; Copies (FEWO_COPY_ALL): requests, withdrawals and cancellations read
      ;; the same for everyone; confirmations and declines get a neutral text
      ;; instead of the one addressed to the requester.
      "copy-requested" (render "request" stay opts)
      "copy-withdrawn" (render "withdrawn" stay opts)
      "copy-cancelled" (render "cancelled" stay opts)

      "copy-confirmed"
      {:subject (str "Bestätigt: " who ", " span)
       :text    (str (hi nil)
                     "der Aufenthalt von " who " ist bestätigt"
                     (when actor (str " (von " actor ")")) ":\n\n"
                     (details stay)
                     (when-some [note (:stay/decision-note stay)]
                       (str "\nNachricht dazu: " note "\n"))
                     (link-line url)
                     footer)}

      "copy-declined"
      {:subject (str "Abgelehnt: Anfrage " who ", " span)
       :text    (str (hi nil)
                     "die Anfrage von " who " ist abgelehnt"
                     (when actor (str " (von " actor ")")) ":\n\n"
                     (details stay)
                     (when-some [note (:stay/decision-note stay)]
                       (str "\nBegründung: " note "\n"))
                     (link-line url)
                     footer)}

      "withdrawn"
      {:subject (str "Zurückgezogen: Anfrage " who ", " span)
       :text    (str (hi nil)
                     who " hat die Anfrage für " (fmt/span stay) " zurückgezogen"
                     (when (and actor (not= actor who)) (str " (zurückgezogen von " actor ")"))
                     ". Es ist nichts weiter zu tun.\n"
                     (link-line url)
                     footer)})))
