(ns euporious.fewo.calendar-test
  (:require [clojure.test :refer [deftest is testing]]
            [euporious.fewo.calendar :as cal])
  (:import [java.time LocalDate YearMonth]))

(defn d [s] (LocalDate/parse s))

(def a {:xt/id 1 :stay/arrival (d "2027-03-10") :stay/departure (d "2027-03-12") :stay/status "confirmed"})
(def b {:xt/id 2 :stay/arrival (d "2027-03-12") :stay/departure (d "2027-03-14") :stay/status "requested"})
(def x {:xt/id 3 :stay/arrival (d "2027-03-11") :stay/departure (d "2027-03-13") :stay/status "declined"})

(deftest night-index-test
  (let [index (cal/night-index [a b x])]
    (is (= #{"2027-03-10" "2027-03-11" "2027-03-12" "2027-03-13"} (set (map str (keys index)))))
    (is (= 1 (:xt/id (index (d "2027-03-11")))))
    (is (= 2 (:xt/id (index (d "2027-03-12")))))
    (testing "confirmed wins over requested on a shared night"
      (let [r {:xt/id 4 :stay/arrival (d "2027-03-09") :stay/departure (d "2027-03-11") :stay/status "requested"}]
        (is (= 1 (:xt/id ((cal/night-index [r a]) (d "2027-03-10")))))
        (is (= 1 (:xt/id ((cal/night-index [a r]) (d "2027-03-10")))))
        (is (= 4 (:xt/id ((cal/night-index [a r]) (d "2027-03-09")))))))))

(deftest day-halves-test
  (let [index (cal/night-index [a b])
        ids   (fn [date] (let [{:keys [am pm]} (cal/day-info index (d date))]
                           [(:xt/id am) (:xt/id pm)]))]
    (is (= [nil 1] (ids "2027-03-10")) "arrival: afternoon only")
    (is (= [1 1] (ids "2027-03-11")))
    (is (= [1 2] (ids "2027-03-12")) "changeover: two halves")
    (is (= [2 nil] (ids "2027-03-14")) "departure: morning only")
    (is (= [nil nil] (ids "2027-03-15")))))

(deftest month-weeks-test
  (let [weeks (cal/month-weeks (YearMonth/of 2027 3))]   ; 1 March 2027 is a Monday
    (is (= (d "2027-03-01") (ffirst weeks)))
    (is (every? #(= 7 (count %)) weeks))
    (is (= 31 (count (remove nil? (apply concat weeks))))))
  (is (= [nil nil nil nil nil nil (d "2027-08-01")] (first (cal/month-weeks (YearMonth/of 2027 8))))))
