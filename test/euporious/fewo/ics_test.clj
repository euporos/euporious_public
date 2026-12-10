(ns euporious.fewo.ics-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [euporious.fewo.ics :as ics])
  (:import [java.time Instant LocalDate]))

(defn- stay [id arrival departure status]
  {:xt/id               (parse-uuid id)
   :stay/arrival        (LocalDate/parse arrival)
   :stay/departure      (LocalDate/parse departure)
   :stay/status         status
   :stay/requester-name "Ben"
   :stay/guest-names    "Ben und Clara"
   :stay/note           "Schlüssel bei Sabine"})

(def expected
  (str/join "\r\n"
            ["BEGIN:VCALENDAR"
             "VERSION:2.0"
             "PRODID:-//euporious//Ferienwohnung Familie//DE"
             "CALSCALE:GREGORIAN"
             "METHOD:PUBLISH"
             "BEGIN:VEVENT"
             "UID:00000000-0000-0000-0000-000000000002@family.bickels-ferienwohnungen.de"
             "DTSTAMP:20261209T120000Z"
             "DTSTART;VALUE=DATE:20270310"
             "DTEND;VALUE=DATE:20270315"
             "SUMMARY:Belegt"
             "TRANSP:OPAQUE"
             "END:VEVENT"
             "BEGIN:VEVENT"
             "UID:00000000-0000-0000-0000-000000000001@family.bickels-ferienwohnungen.de"
             "DTSTAMP:20261209T120000Z"
             "DTSTART;VALUE=DATE:20270315"
             "DTEND;VALUE=DATE:20270320"
             "SUMMARY:Belegt"
             "TRANSP:OPAQUE"
             "END:VEVENT"
             "END:VCALENDAR"
             ""]))

(deftest ics-test
  (let [out (ics/stays->ics [(stay "00000000-0000-0000-0000-000000000001" "2027-03-15" "2027-03-20" "confirmed")
                             (stay "00000000-0000-0000-0000-000000000002" "2027-03-10" "2027-03-15" "confirmed")
                             (stay "00000000-0000-0000-0000-000000000003" "2027-04-01" "2027-04-03" "requested")
                             (stay "00000000-0000-0000-0000-000000000004" "2027-05-01" "2027-05-03" "cancelled")]
                            {:uid-domain "family.bickels-ferienwohnungen.de"
                             :now        (Instant/parse "2026-12-09T12:00:00Z")})]
    (is (= expected out))
    (is (not (str/includes? out "Ben")) "no names, no notes")
    (is (not (str/includes? out "Sabine")))))

(deftest empty-ics-test
  (is (= "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//euporious//Ferienwohnung Familie//DE\r\nCALSCALE:GREGORIAN\r\nMETHOD:PUBLISH\r\nEND:VCALENDAR\r\n"
         (ics/stays->ics [] {:uid-domain "x" :now (Instant/now)}))))
