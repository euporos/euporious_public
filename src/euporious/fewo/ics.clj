(ns euporious.fewo.ics
  "Occupancy as an iCalendar feed (RFC 5545), prepared for step 2: the public
  website and FeWo-direkt will import it. Deliberately no route yet; later it
  is served under a secret-token URL outside the sign-in.

  Only confirmed stays count as occupied (a pending request is not a
  booking). Every stay is an all-day VEVENT with an exclusive DTEND, i.e. the
  departure day itself stays bookable, and the generic summary \"Belegt\": no
  names, no notes."
  (:require [clojure.string :as str])
  (:import [java.time Instant LocalDate ZoneOffset]
           [java.time.format DateTimeFormatter]))

(def ^:private date-fmt (DateTimeFormatter/ofPattern "yyyyMMdd"))
(def ^:private stamp-fmt (-> (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
                             (.withZone ZoneOffset/UTC)))

(defn- ics-date [^LocalDate d] (.format date-fmt d))

(defn stays->ics
  "`stays` -> the feed as a string with CRLF line endings.
  `uid-domain` makes the UIDs globally unique; `now` (an Instant) is the
  DTSTAMP, passed in so the output is reproducible."
  [stays {:keys [uid-domain ^Instant now]}]
  (let [stamp  (.format stamp-fmt now)
        events (for [{:keys [xt/id] :stay/keys [arrival departure]}
                     (->> stays
                          (filter #(= "confirmed" (:stay/status %)))
                          (sort-by (juxt :stay/arrival :stay/departure)))]
                 ["BEGIN:VEVENT"
                  (str "UID:" id "@" uid-domain)
                  (str "DTSTAMP:" stamp)
                  (str "DTSTART;VALUE=DATE:" (ics-date arrival))
                  (str "DTEND;VALUE=DATE:" (ics-date departure))
                  "SUMMARY:Belegt"
                  "TRANSP:OPAQUE"
                  "END:VEVENT"])]
    (str (str/join "\r\n" (concat ["BEGIN:VCALENDAR"
                                   "VERSION:2.0"
                                   "PRODID:-//euporious//Ferienwohnung Familie//DE"
                                   "CALSCALE:GREGORIAN"
                                   "METHOD:PUBLISH"]
                                  (apply concat events)
                                  ["END:VCALENDAR"]))
         "\r\n")))
