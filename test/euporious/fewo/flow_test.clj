(ns euporious.fewo.flow-test
  "The booking flow end to end: real site handler, in-memory XTDB, mails
  captured in site-client/sent."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [euporious.fewo :as fewo]
            [euporious.fewo.rules :as rules]
            [euporious.site-client :refer [*ctx* client fewo-host location request sent
                                           session session-token sign-in token
                                           with-system]]))

(use-fixtures :once with-system)

(defn day
  "A date `n` days from today, as the form sends it."
  [n]
  (str (.plusDays (rules/today) n)))

(defn submit
  "Posts the request form as `c`."
  [c params]
  (request c :post fewo-host "/anfrage"
           :token (token c fewo-host "/anfrage")
           :params params))

(defn stay-id [resp]
  (some->> (location resp) (re-find #"/aufenthalt/([0-9a-f-]{36})") second parse-uuid))

(defn stay [id] (fewo/get-stay *ctx* id))

(declare act)

(defn member [email] (sign-in (client) fewo-host email))

(deftest mail-link-survives-sign-in-test
  (let [c    (client)
        path (str "/aufenthalt/" (random-uuid))]
    (is (= (str "https://" fewo-host "/?error=not-signed-in")
           (location (request c :get fewo-host path))))
    (sign-in c fewo-host "ben@example.com")
    (let [resp (request c :get fewo-host "/")]
      (is (= 303 (:status resp)))
      (is (str/ends-with? (location resp) path)))
    (testing "only once"
      (is (= 200 (:status (request c :get fewo-host "/")))))))

(deftest request-test
  (let [ben  (member "ben@example.com")
        anna (member "anna@example.com")
        mama (member "mama@example.com")]
    (testing "a family member's request is pending"
      (let [resp (submit ben {:arrival (day 30) :departure (day 35) :guests "2"
                              :guest-names "Ben und Clara"})
            s    (stay (stay-id resp))]
        (is (= 303 (:status resp)))
        (is (str/includes? (location resp) "?ok=angefragt"))
        (is (= "requested" (:stay/status s)))
        (is (= "Ben Beispiel" (:stay/requester-name s)))
        (is (= "ben@example.com" (:stay/requester-email s)))
        (is (= (:uid (session ben)) (:stay/requester-user s)))
        (is (= "family" (:stay/source s)))
        (testing "everyone signed in sees it in the calendar"
          (is (str/includes? (:body (request anna :get fewo-host "/")) "Ben Beispiel")))))
    (testing "overlapping a pending request: warning first, then it goes through"
      (let [params {:arrival (day 33) :departure (day 37) :guests "3" :guest-names "Anna & Co"}
            resp   (submit anna params)]
        (is (= 200 (:status resp)))
        (is (str/includes? (:body resp) "offene Anfrage"))
        (is (str/includes? (:body resp) "Trotzdem anfragen"))
        (let [resp (submit anna (assoc params :ack "1"))]
          (is (= "requested" (:stay/status (stay (stay-id resp))))))))
    (testing "invalid input is rejected"
      (is (= 422 (:status (submit anna {:arrival (day -1) :departure (day 2) :guests "1"
                                        :guest-names "x"}))))
      (is (= 422 (:status (submit anna {:arrival (day 5) :departure (day 5) :guests "1"
                                        :guest-names "x"}))))
      (is (= 422 (:status (submit anna {:arrival (day 5) :departure (day 6) :guests "0"
                                        :guest-names "x"}))))
      (is (= 422 (:status (submit anna {:arrival (day 5) :departure (day 6) :guests "1"})))))
    (testing "an approver's own stay is a request, which they may confirm themselves"
      (let [resp (submit mama {:arrival (day 60) :departure (day 64) :guests "1"
                               :guest-names "Mama"})
            id   (stay-id resp)]
        (is (str/ends-with? (get-in resp [:headers "location"]) "?ok=angefragt-freigabe"))
        (is (= "requested" (:stay/status (stay id))))
        (is (nil? (:stay/decided-by (stay id))))
        (is (= 303 (:status (act mama id "bestaetigen"))))
        (is (= "confirmed" (:stay/status (stay id))))
        (is (= (:uid (session mama)) (:stay/decided-by (stay id))))
        (testing "and then blocks new requests"
          (let [resp (submit ben {:arrival (day 63) :departure (day 66) :guests "1"
                                  :guest-names "Ben"})]
            (is (= 422 (:status resp)))
            (is (str/includes? (:body resp) "fest belegt"))))
        (testing "a changeover day is fine"
          (is (= 303 (:status (submit ben {:arrival (day 64) :departure (day 66) :guests "1"
                                           :guest-names "Ben"})))))))
    (testing "an approver can request a stay for someone else"
      (let [resp (submit mama {:arrival (day 90) :departure (day 92) :guests "4"
                               :guest-names "Familie Huber" :for-name "Tante Erna"})
            s    (stay (stay-id resp))]
        (is (= "requested" (:stay/status s)))
        (is (= "Tante Erna" (:stay/requester-name s)))
        (is (nil? (:stay/requester-user s)))
        (is (nil? (:stay/requester-email s)))))
    (testing "non-approvers cannot use the on-behalf fields"
      (let [s (stay (stay-id (submit anna {:arrival (day 100) :departure (day 101) :guests "1"
                                           :guest-names "Anna" :for-name "Jemand"})))]
        (is (= "anna" (:stay/requester-name s)))
        (is (= "requested" (:stay/status s)))))))

(deftest approver-own-request-overlapping-pending-test
  (let [ben  (member "ben@example.com")
        mama (member "mama@example.com")
        pend (stay-id (submit ben {:arrival (day 200) :departure (day 205) :guests "2"
                                   :guest-names "Ben"}))
        p    {:arrival (day 203) :departure (day 207) :guests "2" :guest-names "Mama"}]
    (testing "an approver gets the same warning as everyone else"
      (is (str/includes? (:body (submit mama p)) "Trotzdem anfragen")))
    (let [id (stay-id (submit mama (assoc p :ack "1")))]
      (is (= "requested" (:stay/status (stay id))))
      (is (= "requested" (:stay/status (stay pend))) "nothing is declined by a request")
      (testing "confirming it herself declines the overlapping request"
        (act mama id "bestaetigen")
        (is (= "confirmed" (:stay/status (stay id))))
        (is (= "declined" (:stay/status (stay pend))))
        (is (= fewo/auto-decline-note (:stay/decision-note (stay pend))))))))

(deftest write-time-check-test
  (testing "a confirmed stay that appears between check and write blocks the insert"
    (let [user  {:id (random-uuid) :email "ben@example.com" :name "Ben" :approver? false}
          mk    #(:stay (fewo/parse-request {:arrival (day 300) :departure (day 303)
                                             :guests "1" :guest-names "x"}
                                            user))
          first (fewo/create-stay! *ctx* (assoc (mk) :stay/status "confirmed"))
          again (fewo/create-stay! *ctx* (mk))]
      (is (= :ok first))
      (is (= :conflict again)))))

(deftest stay-page-test
  (let [ben  (member "ben@example.com")
        id   (stay-id (submit ben {:arrival (day 400) :departure (day 401) :guests "1"
                                   :guest-names "Ben"}))]
    (is (str/includes? (:body (request ben :get fewo-host (str "/aufenthalt/" id))) "angefragt"))
    (is (= 404 (:status (request ben :get fewo-host (str "/aufenthalt/" (random-uuid))))))
    (is (= 303 (:status (request (client) :get fewo-host (str "/aufenthalt/" id)))))))

(defn act
  "Posts one of the stay actions (bestaetigen, ablehnen, …) as `c`."
  [c id verb & [params]]
  (request c :post fewo-host (str "/aufenthalt/" id "/" verb)
           :token (token c fewo-host (str "/aufenthalt/" id))
           :params params))

(deftest approver-actions-test
  (let [ben  (member "ben@example.com")
        anna (member "anna@example.com")
        mama (member "mama@example.com")
        req  (fn [c from to] (stay-id (submit c {:arrival (day from) :departure (day to) :guests "2"
                                                 :guest-names "x" :ack "1"})))
        a    (req ben 500 505)
        b    (req anna 503 508)
        c    (req anna 505 507)]
    (testing "a non-approver can neither confirm nor decline, not even their own request"
      (is (= 403 (:status (act ben a "bestaetigen"))))
      (is (= 403 (:status (act ben a "ablehnen"))))
      (is (= 403 (:status (act anna a "bestaetigen"))))
      (is (= "requested" (:stay/status (stay a)))))
    (testing "the stay page offers the decision to approvers only"
      (is (str/includes? (:body (request mama :get fewo-host (str "/aufenthalt/" a))) "Entscheiden"))
      (is (not (str/includes? (:body (request ben :get fewo-host (str "/aufenthalt/" a))) "Entscheiden")))
      (is (str/includes? (:body (request mama :get fewo-host (str "/aufenthalt/" a)))
                         "Bestätigen und 1 Anfrage ablehnen")))
    (testing "confirming declines the overlapping request, not the changeover one"
      (let [resp (act mama a "bestaetigen" {:note "Viel Spaß!"})]
        (is (str/ends-with? (location resp) "?ok=bestaetigt"))
        (is (= "confirmed" (:stay/status (stay a))))
        (is (= "Viel Spaß!" (:stay/decision-note (stay a))))
        (is (= (:uid (session mama)) (:stay/decided-by (stay a))))
        (is (= "declined" (:stay/status (stay b))))
        (is (= "requested" (:stay/status (stay c))))))
    (testing "a final status cannot be decided again"
      (is (= 403 (:status (act mama b "bestaetigen"))))
      (is (= 403 (:status (act mama a "ablehnen")))))
    (testing "declining with a reason"
      (act mama c "ablehnen" {:note "Da sind wir selbst dort."})
      (is (= "declined" (:stay/status (stay c))))
      (is (= "Da sind wir selbst dort." (:stay/decision-note (stay c)))))))

(deftest confirm-write-time-check-test
  (testing "confirm! re-checks overlaps when writing, not only on the page"
    (let [ben  (member "ben@example.com")
          mama {:id (random-uuid) :email "mama@example.com" :approver? true}
          a    (stay (stay-id (submit ben {:arrival (day 600) :departure (day 604) :guests "1"
                                           :guest-names "x"})))
          b    (stay (stay-id (submit ben {:arrival (day 602) :departure (day 606) :guests "1"
                                           :guest-names "x" :ack "1"})))]
      ;; Both pages were rendered while both were pending; now a is confirmed …
      (is (= :ok (:result (fewo/confirm! *ctx* a mama nil))))
      ;; … and confirming b (from a page rendered before) must fail.
      (is (= :overlaps-confirmed (:result (fewo/confirm! *ctx* b mama nil))))
      (is (= "declined" (:stay/status (stay (:xt/id b)))))
      (testing "and the ASSERT catches what the pre-check cannot see"
        (let [c (stay (stay-id (submit ben {:arrival (day 610) :departure (day 612) :guests "1"
                                            :guest-names "x"})))
              d (stay (stay-id (submit ben {:arrival (day 611) :departure (day 613) :guests "1"
                                            :guest-names "x" :ack "1"})))]
          (with-redefs [fewo/all-stays (constantly [c])]
            (fewo/confirm! *ctx* c mama nil))
          (is (= "confirmed" (:stay/status (stay (:xt/id c)))))
          ;; the pre-check sees no confirmed stay (as if read before c was confirmed)
          (is (= :conflict (:result (with-redefs [fewo/all-stays (constantly [d])]
                                      (fewo/confirm! *ctx* d mama nil)))))
          (is (= "requested" (:stay/status (stay (:xt/id d))))))))))

(defn mails-since
  "[to subject] of the mails sent since `n`."
  [n]
  (mapv (juxt :to :subject) (drop n @sent)))

(deftest mails-test
  (let [ben  (member "ben@example.com")
        mama (member "mama@example.com")]
    (testing "a new request goes to both approvers, with the link to the stay"
      (let [n    (count @sent)
            id   (stay-id (submit ben {:arrival (day 700) :departure (day 702) :guests "2"
                                       :guest-names "Ben und Clara"}))
            ms   (drop n @sent)]
        (is (= #{"mama@example.com" "oliver@example.com"} (set (map :to ms))))
        (is (every? #(str/starts-with? (:subject %) "Neue Anfrage: Ben Beispiel") ms))
        (is (every? #(str/includes? (:text %) (str "https://" fewo-host "/aufenthalt/" id)) ms))
        (is (= 2 (count (:stay/mails (stay id)))))
        (testing "confirming sends exactly two mails: requester and Sabine"
          (let [n (count @sent)]
            (act mama id "bestaetigen")
            (is (= [["ben@example.com" true] ["sabine@example.com" true]]
                   (map (fn [[to subj]]
                          [to (str/starts-with? subj (if (= to "ben@example.com")
                                                       "Bestätigt: Ferienwohnung"
                                                       "Familienwohnung belegt:"))])
                        (mails-since n))))
            (is (= 2 (count (mails-since n))))
            (is (not (str/includes? (:text (last @sent)) "http"))
                "Sabine has no login, so no link")))))
    (testing "an approver's own request goes to the other approver; confirming it tells Sabine"
      (let [n  (count @sent)
            id (stay-id (submit mama {:arrival (day 720) :departure (day 722) :guests "1"
                                      :guest-names "Mama"}))]
        (is (= ["oliver@example.com"] (map first (mails-since n))))
        (let [n (count @sent)]
          (act mama id "bestaetigen")
          (is (= ["sabine@example.com"] (map first (mails-since n)))))))
    (testing "declined requests overlapping a confirmation get their own mail"
      (let [a (stay-id (submit ben {:arrival (day 730) :departure (day 735) :guests "1"
                                    :guest-names "x"}))
            m (stay-id (submit mama {:arrival (day 733) :departure (day 736) :guests "1"
                                     :guest-names "Mama" :ack "1"}))
            n (count @sent)]
        (act mama m "bestaetigen")
        (is (= #{"sabine@example.com" "ben@example.com"} (set (map first (mails-since n)))))
        (is (some #(str/starts-with? (second %) "Abgelehnt") (mails-since n)))
        (is (= "declined" (:stay/status (stay a))))))))

(deftest failed-mail-test
  (let [ben  (member "ben@example.com")
        mama (member "mama@example.com")
        id   (stay-id (submit ben {:arrival (day 800) :departure (day 801) :guests "1"
                                   :guest-names "Ben"}))]
    (with-redefs [euporious.email/send-email
                  (fn [_ opts] (if (= "sabine@example.com" (:to opts))
                                 false
                                 (do (swap! sent conj opts) true)))]
      (act mama id "bestaetigen"))
    (testing "the confirmation is saved even though a mail failed"
      (is (= "confirmed" (:stay/status (stay id)))))
    (testing "the failure is recorded and shown, with resend for approvers only"
      (is (= [["confirmed-notify" "sabine@example.com"]] (euporious.fewo.mail/failed (stay id))))
      (let [page (:body (request mama :get fewo-host (str "/aufenthalt/" id)))]
        (is (str/includes? page "konnten nicht verschickt werden"))
        (is (str/includes? page "Noch einmal senden")))
      (is (not (str/includes? (:body (request ben :get fewo-host (str "/aufenthalt/" id)))
                              "Noch einmal senden")))
      (is (= 403 (:status (act ben id "erneut-senden")))))
    (testing "resending delivers it and clears the notice"
      (let [n (count @sent)]
        (is (str/ends-with? (location (act mama id "erneut-senden")) "?ok=gesendet"))
        (is (= [["sabine@example.com"]] (map (comp vector first) (mails-since n))))
        (is (= [] (euporious.fewo.mail/failed (stay id))))))))

(deftest withdraw-and-cancel-test
  (let [ben  (member "ben@example.com")
        anna (member "anna@example.com")
        mama (member "mama@example.com")
        req  #(stay-id (submit ben {:arrival (day %1) :departure (day %2) :guests "2"
                                    :guest-names "Ben"}))]
    (testing "only the requester and approvers may withdraw"
      (let [id (req 900 902)]
        (is (= 403 (:status (act anna id "stornieren"))))
        (is (not (str/includes? (:body (request anna :get fewo-host (str "/aufenthalt/" id)))
                                "zurückziehen")))
        (let [n (count @sent)]
          (is (str/ends-with? (location (act ben id "stornieren")) "?ok=zurueckgezogen"))
          (is (= "cancelled" (:stay/status (stay id))))
          (testing "withdrawing a pending request tells the approvers"
            (is (= #{"mama@example.com" "oliver@example.com"} (set (map first (mails-since n)))))
            (is (every? #(str/starts-with? (second %) "Zurückgezogen") (mails-since n)))))
        (testing "cancelled is final and gone from the calendar"
          (is (= 403 (:status (act mama id "bestaetigen"))))
          (is (= 403 (:status (act ben id "stornieren"))))
          (is (str/includes? (:body (request ben :get fewo-host (str "/aufenthalt/" id)))
                             "zurückgezogen")))))
    (testing "cancelling a confirmed stay notifies Sabine, the approvers and the requester"
      (let [id (req 910 914)]
        (act mama id "bestaetigen")
        (let [n (count @sent)]
          (is (str/ends-with? (location (act ben id "stornieren")) "?ok=storniert"))
          (is (= "cancelled" (:stay/status (stay id))))
          (is (= (:uid (session ben)) (:stay/cancelled-by (stay id))))
          (is (= #{"sabine@example.com" "mama@example.com" "oliver@example.com"}
                 (set (map first (mails-since n)))))
          (is (every? #(str/starts-with? (second %) "Storniert") (mails-since n))))
        (testing "the dates are free again"
          (is (= 303 (:status (submit anna {:arrival (day 910) :departure (day 914) :guests "1"
                                            :guest-names "Anna"})))))))
    (testing "an approver can cancel someone else's confirmed stay"
      (let [id (req 920 921)]
        (act mama id "bestaetigen")
        (let [n (count @sent)]
          (act mama id "stornieren")
          (is (= "cancelled" (:stay/status (stay id))))
          (is (= #{"sabine@example.com" "oliver@example.com" "ben@example.com"}
                 (set (map first (mails-since n))))))))))
