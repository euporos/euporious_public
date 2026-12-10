(ns euporious.fewo.mail-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [euporious.fewo.mail :as mail])
  (:import [java.time LocalDate ZonedDateTime]))

(def cfg {:approvers #{"mama@example.com" "oliver@example.com"}
          :notify    ["sabine@example.com"]})

(def stay {:xt/id                (random-uuid)
           :stay/arrival         (LocalDate/parse "2027-03-12")
           :stay/departure       (LocalDate/parse "2027-03-14")
           :stay/guests          2
           :stay/guest-names     "Ben und Clara"
           :stay/requester-name  "Ben"
           :stay/requester-email "ben@example.com"
           :stay/status          "requested"})

(deftest plan-test
  (is (= [["request" "mama@example.com"] ["request" "oliver@example.com"]]
         (mail/plan :requested stay cfg "ben@example.com")))
  (testing "confirmation: requester and Sabine, exactly two"
    (is (= [["confirmed" "ben@example.com"] ["confirmed-notify" "sabine@example.com"]]
           (mail/plan :confirmed stay cfg "mama@example.com"))))
  (testing "an approver's own stay: only Sabine"
    (is (= [["confirmed-notify" "sabine@example.com"]]
           (mail/plan :confirmed (assoc stay :stay/requester-email "mama@example.com")
                      cfg "mama@example.com"))))
  (testing "entered for someone without an address: only Sabine"
    (is (= [["confirmed-notify" "sabine@example.com"]]
           (mail/plan :confirmed (dissoc stay :stay/requester-email) cfg "mama@example.com"))))
  (is (= [["declined" "ben@example.com"]] (mail/plan :declined stay cfg "oliver@example.com")))
  (is (= [["withdrawn" "mama@example.com"] ["withdrawn" "oliver@example.com"]]
         (mail/plan :withdrawn stay cfg "ben@example.com")))
  (testing "cancelling a confirmed stay: Sabine, approvers and requester, not the actor"
    (is (= [["cancelled" "sabine@example.com"] ["cancelled" "oliver@example.com"]
            ["cancelled" "ben@example.com"]]
           (mail/plan :cancelled stay cfg "mama@example.com"))))
  (testing "one mail per address (trial run: notify = an approver)"
    (is (= [["cancelled" "oliver@example.com"] ["cancelled" "ben@example.com"]]
           (mail/plan :cancelled stay (assoc cfg :notify ["oliver@example.com"]) "mama@example.com")))
    (is (= [["confirmed" "ben@example.com"] ["confirmed-notify" "oliver@example.com"]]
           (mail/plan :confirmed stay (assoc cfg :notify ["oliver@example.com"]) "oliver@example.com")))))

(deftest failed-test
  (let [at (ZonedDateTime/now)
        s  (assoc stay :stay/mails [{:kind "confirmed" :to "a@example.com" :ok false :at at}
                                    {:kind "confirmed-notify" :to "s@example.com" :ok false :at at}
                                    {:kind "confirmed" :to "a@example.com" :ok true :at at}])]
    (is (= [["confirmed-notify" "s@example.com"]] (mail/failed s)))
    (is (= [] (mail/failed stay)))))

(deftest render-test
  (let [{:keys [subject text]} (mail/render "request" stay
                                            {:url "https://x/aufenthalt/1"
                                             :overlaps [(assoc stay :stay/requester-name "Anna")]})]
    (is (= "Neue Anfrage: Ben, 12.03.–14.03.2027" subject))
    (is (str/includes? text "Fr., 12.03.2027 bis So., 14.03.2027 (2 Nächte)"))
    (is (str/includes? text "Ben und Clara"))
    (is (str/includes? text "offene Anfrage"))
    (is (str/includes? text "- Anna"))
    (is (str/includes? text "https://x/aufenthalt/1")))
  (testing "Sabine's mail: names, people, dates, no link"
    (let [{:keys [text]} (mail/render "confirmed-notify" stay {:url nil})]
      (is (str/includes? text "Ben und Clara"))
      (is (str/includes? text "Personen:  2"))
      (is (str/includes? text "So., 14.03.2027"))
      (is (not (str/includes? text "http")))))
  (is (str/includes? (:text (mail/render "declined" (assoc stay :stay/decision-note "Leider belegt") {}))
                     "Begründung: Leider belegt"))
  (is (str/includes? (:text (mail/render "cancelled" stay {:actor "Mama"})) "storniert (von Mama)"))
  (is (str/includes? (:text (mail/render "cancelled" stay {:actor "Ben"})) "von Ben ist storniert:"))
  (is (not (str/includes? (:text (mail/render "cancelled" (assoc stay :stay/note "Hund") {})) "Hund"))
      "the cancellation also goes to Sabine: no family-internal note"))
