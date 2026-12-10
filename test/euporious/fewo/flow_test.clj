(ns euporious.fewo.flow-test
  "The booking flow end to end: real site handler, in-memory XTDB, mails
  captured in site-client/sent."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [euporious.fewo :as fewo]
            [euporious.fewo.rules :as rules]
            [euporious.site-client :refer [*ctx* client fewo-host location request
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
    (testing "an approver's own stay is confirmed at once"
      (let [resp (submit mama {:arrival (day 60) :departure (day 64) :guests "1"
                               :guest-names "Mama"})
            s    (stay (stay-id resp))]
        (is (= "confirmed" (:stay/status s)))
        (is (= (:uid (session mama)) (:stay/decided-by s)))
        (testing "and blocks new requests"
          (let [resp (submit ben {:arrival (day 63) :departure (day 66) :guests "1"
                                  :guest-names "Ben"})]
            (is (= 422 (:status resp)))
            (is (str/includes? (:body resp) "fest belegt"))))
        (testing "a changeover day is fine"
          (is (= 303 (:status (submit ben {:arrival (day 64) :departure (day 66) :guests "1"
                                           :guest-names "Ben"})))))))
    (testing "an approver can enter a stay for someone else"
      (let [resp (submit mama {:arrival (day 90) :departure (day 92) :guests "4"
                               :guest-names "Familie Huber" :for-name "Tante Erna"})
            s    (stay (stay-id resp))]
        (is (= "confirmed" (:stay/status s)))
        (is (= "Tante Erna" (:stay/requester-name s)))
        (is (nil? (:stay/requester-user s)))
        (is (nil? (:stay/requester-email s)))))
    (testing "non-approvers cannot use the on-behalf fields"
      (let [s (stay (stay-id (submit anna {:arrival (day 100) :departure (day 101) :guests "1"
                                           :guest-names "Anna" :for-name "Jemand"})))]
        (is (= "anna" (:stay/requester-name s)))
        (is (= "requested" (:stay/status s)))))))

(deftest approver-entry-declines-pending-test
  (let [ben  (member "ben@example.com")
        mama (member "mama@example.com")
        pend (stay-id (submit ben {:arrival (day 200) :departure (day 205) :guests "2"
                                   :guest-names "Ben"}))
        p    {:arrival (day 203) :departure (day 207) :guests "2" :guest-names "Mama"}]
    (is (str/includes? (:body (submit mama p)) "werden diese Anfragen abgelehnt"))
    (let [s (stay (stay-id (submit mama (assoc p :ack "1"))))]
      (is (= "confirmed" (:stay/status s)))
      (is (= "declined" (:stay/status (stay pend))))
      (is (= fewo/auto-decline-note (:stay/decision-note (stay pend)))))))

(deftest write-time-check-test
  (testing "a confirmed stay that appears between check and write blocks the insert"
    (let [user  {:id (random-uuid) :email "ben@example.com" :name "Ben" :approver? false}
          mk    (fn [status] (-> (fewo/parse-request {:arrival (day 300) :departure (day 303)
                                                      :guests "1" :guest-names "x"}
                                                     (assoc user :approver? (= status "confirmed")))
                                 :stay))
          first (fewo/create-stay! *ctx* (mk "confirmed") [] user)
          again (fewo/create-stay! *ctx* (mk "confirmed") [] user)]
      (is (= :ok (:result first)))
      (is (= :conflict (:result again))))))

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
