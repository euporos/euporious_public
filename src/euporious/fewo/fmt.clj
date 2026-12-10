(ns euporious.fewo.fmt
  "German wording and date formatting shared by pages and mails."
  (:require [euporious.fewo.rules :as rules])
  (:import [java.time LocalDate YearMonth ZonedDateTime]
           [java.time.format DateTimeFormatter]
           [java.util Locale]))

(def ^:private de Locale/GERMAN)
(def ^:private date-fmt (DateTimeFormatter/ofPattern "EE, dd.MM.yyyy" de))
(def ^:private short-fmt (DateTimeFormatter/ofPattern "dd.MM." de))
(def ^:private month-fmt (DateTimeFormatter/ofPattern "MMMM yyyy" de))
(def ^:private date-time-fmt (DateTimeFormatter/ofPattern "dd.MM.yyyy, HH:mm 'Uhr'" de))

(defn date
  "Fr., 12.03.2027"
  [^LocalDate d]
  (.format date-fmt d))

(defn short-date
  "12.03."
  [^LocalDate d]
  (.format short-fmt d))

(defn month
  "März 2027"
  [^YearMonth ym]
  (.format month-fmt ym))

(defn date-time [^ZonedDateTime zdt]
  (.format date-time-fmt (.withZoneSameInstant zdt rules/berlin)))

(defn nights [n]
  (str n (if (= 1 n) " Nacht" " Nächte")))

(defn people [n]
  (str n (if (= 1 n) " Person" " Personen")))

(defn span
  "Fr., 12.03.2027 bis So., 14.03.2027 (2 Nächte)"
  [{:stay/keys [arrival departure] :as stay}]
  (str (date arrival) " bis " (date departure) " (" (nights (rules/nights stay)) ")"))

(defn short-span
  "12.03.–14.03."
  [{:stay/keys [arrival departure]}]
  (str (short-date arrival) "–" (short-date departure)))

(defn status
  "A cancelled stay that had been decided on (confirmed) was cancelled; one
  that had not was a withdrawn request."
  [{:stay/keys [status decided-at]}]
  (case status
    "requested" "angefragt"
    "confirmed" "bestätigt"
    "declined"  "abgelehnt"
    "cancelled" (if decided-at "storniert" "zurückgezogen")
    status))
