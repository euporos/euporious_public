(ns euporious.email-test
  (:require [clojure.test :refer [deftest is testing]]
            [euporious.email :as email]))

(deftest site-account-test
  (let [global {:smtp/host "smtp.example.com" :smtp/user "technical@example.com"
                :smtp/pass (delay "global") :smtp/from "technical@example.com"}
        site   {:smtp {:user :fewo/smtp-user :pass :fewo/smtp-pass}}]
    (testing "a site with its own account sends as that account"
      (let [ctx (email/site-account (assoc global :site site
                                           :fewo/smtp-user "family@example.com"
                                           :fewo/smtp-pass (delay "own")))]
        (is (= "family@example.com" (:smtp/user ctx) (:smtp/from ctx)))
        (is (= "own" (force (:smtp/pass ctx))))
        (is (= "smtp.example.com" (:smtp/host ctx)))))
    (testing "without the password it falls back to the global account"
      (let [ctx (email/site-account (assoc global :site site :fewo/smtp-user "family@example.com"))]
        (is (= "technical@example.com" (:smtp/user ctx) (:smtp/from ctx)))
        (is (= "global" (force (:smtp/pass ctx))))))
    (testing "sites without :smtp are untouched"
      (is (= (assoc global :site {}) (email/site-account (assoc global :site {})))))))
