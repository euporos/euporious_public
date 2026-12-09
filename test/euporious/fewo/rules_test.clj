(ns euporious.fewo.rules-test
  (:require [clojure.test :refer [deftest is testing]]
            [euporious.fewo.rules :as rules])
  (:import [java.time LocalDate]))

(defn d [s] (LocalDate/parse s))

(defn stay
  ([arrival departure] (stay arrival departure "requested"))
  ([arrival departure status & {:as extra}]
   (merge {:xt/id          (random-uuid)
           :stay/arrival   (d arrival)
           :stay/departure (d departure)
           :stay/status    status
           :stay/guests    2}
          extra)))

(def today (d "2027-03-01"))

(deftest overlap-test
  (testing "half-open intervals: a departure day can be the next arrival day"
    (is (not (rules/overlaps? (stay "2027-03-10" "2027-03-15") (stay "2027-03-15" "2027-03-20"))))
    (is (not (rules/overlaps? (stay "2027-03-15" "2027-03-20") (stay "2027-03-10" "2027-03-15")))))
  (testing "one shared night is an overlap"
    (is (rules/overlaps? (stay "2027-03-10" "2027-03-15") (stay "2027-03-14" "2027-03-20")))
    (is (rules/overlaps? (stay "2027-03-10" "2027-03-20") (stay "2027-03-12" "2027-03-13")))
    (is (rules/overlaps? (stay "2027-03-12" "2027-03-13") (stay "2027-03-10" "2027-03-20")))
    (is (rules/overlaps? (stay "2027-03-10" "2027-03-15") (stay "2027-03-10" "2027-03-15")))))

(deftest nights-test
  (is (= 5 (rules/nights (stay "2027-03-10" "2027-03-15"))))
  (is (= 1 (rules/nights (stay "2027-02-28" "2027-03-01")))))

(deftest request-errors-test
  (let [confirmed (stay "2027-03-10" "2027-03-15" "confirmed")
        requested (stay "2027-03-20" "2027-03-25" "requested")
        declined  (stay "2027-04-01" "2027-04-10" "declined")
        stays     [confirmed requested declined]
        check     #(rules/request-errors % stays today)]
    (is (= [] (check (stay "2027-03-15" "2027-03-18"))) "changeover day with a confirmed stay is fine")
    (is (= [] (check (stay "2027-03-01" "2027-03-02"))) "arrival today is fine")
    (is (= [] (check (stay "2027-04-02" "2027-04-05"))) "declined stays do not block")
    (is (= [:overlaps-confirmed] (check (stay "2027-03-14" "2027-03-16"))))
    (is (= [:arrival-in-past] (check (stay "2027-02-28" "2027-03-02"))))
    (is (= [:departure-not-after] (check (stay "2027-03-05" "2027-03-05"))))
    (is (= [:departure-not-after] (check (stay "2027-03-06" "2027-03-05"))))
    (is (= [:dates-missing] (check {:stay/arrival (d "2027-03-05") :stay/guests 1})))
    (is (= [:guests] (check (stay "2027-05-01" "2027-05-03" "requested" :stay/guests 0))))
    (is (= [:guests] (check (dissoc (stay "2027-05-01" "2027-05-03") :stay/guests))))
    (testing "a pending request does not block, it warns"
      (let [new (stay "2027-03-22" "2027-03-28")]
        (is (= [] (check new)))
        (is (= [requested] (rules/request-warnings new stays)))
        (is (= [] (rules/request-warnings (stay "2027-03-25" "2027-03-28") stays)))))))

(deftest roles-and-actions-test
  (let [uid       (random-uuid)
        requester {:id uid :email "ben@example.com" :approver? false}
        other     {:id (random-uuid) :email "anna@example.com" :approver? false}
        approver  {:id (random-uuid) :email "mama@example.com" :approver? true}
        requested (stay "2027-03-10" "2027-03-15" "requested" :stay/requester-user uid)
        confirmed (assoc requested :stay/status "confirmed")
        roles     #(rules/roles % %2)]
    (is (= #{:requester} (roles requester requested)))
    (is (= #{} (roles other requested)))
    (is (= #{:approver} (roles approver requested)))
    (testing "on-behalf stays: the requester is matched by address"
      (is (= #{:requester} (roles other (assoc requested :stay/requester-user nil
                                                :stay/requester-email "anna@example.com")))))
    (testing "requested"
      (is (= #{:confirm :decline :withdraw} (rules/actions requested #{:approver})))
      (is (= #{:withdraw} (rules/actions requested #{:requester})))
      (is (= #{} (rules/actions requested #{}))))
    (testing "confirmed"
      (is (= #{:cancel} (rules/actions confirmed #{:approver})))
      (is (= #{:cancel} (rules/actions confirmed #{:requester})))
      (is (= #{} (rules/actions confirmed #{}))))
    (testing "declined and cancelled are final"
      (doseq [status ["declined" "cancelled"]]
        (is (= #{} (rules/actions (assoc requested :stay/status status) #{:approver :requester})))))
    (testing "transitions"
      (is (rules/may-transition? requested "confirmed" #{:approver}))
      (is (not (rules/may-transition? requested "confirmed" #{:requester})))
      (is (not (rules/may-transition? requested "declined" #{:requester})))
      (is (not (rules/may-transition? confirmed "declined" #{:approver})))
      (is (not (rules/may-transition? confirmed "requested" #{:approver})))
      (is (not (rules/may-transition? (assoc requested :stay/status "cancelled") "confirmed" #{:approver}))))))

(deftest confirm-check-test
  (let [a (stay "2027-03-10" "2027-03-15" "requested")
        b (stay "2027-03-12" "2027-03-18" "requested")
        c (stay "2027-03-15" "2027-03-20" "requested")
        x (stay "2027-03-14" "2027-03-16" "confirmed")]
    (is (= {:error nil :blocking [] :to-decline [b]} (rules/confirm-check a [a b c])))
    (is (= :overlaps-confirmed (:error (rules/confirm-check a [a b x]))))
    (is (= [x] (:blocking (rules/confirm-check a [a b x]))))
    (is (= :not-requested (:error (rules/confirm-check x [a x]))))))
