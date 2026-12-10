(ns euporious.fewo-test
  "Site, sign-in and config tests for the family booking site."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [euporious.fewo :as fewo]
            [euporious.fewo.config :as config]
            [euporious.sites :as sites]))

(def emails "Mama Beispiel <mama@example.com>, Oliver <OLIVER@example.com>; ben@example.com\n\"Anna B.\" <anna@example.com>")

(deftest parse-entries-test
  (is (= [{:email "mama@example.com" :name "Mama Beispiel"}
          {:email "oliver@example.com" :name "Oliver"}
          {:email "ben@example.com" :name nil}
          {:email "anna@example.com" :name "Anna B."}]
         (config/parse-entries emails)))
  (testing "plain addresses, also whitespace separated, still work"
    (is (= ["a@example.com" "b@example.com" "c@example.com"]
           (map :email (config/parse-entries " a@example.com b@example.com, c@example.com ,,")))))
  (is (= [] (config/parse-entries nil)))
  (is (= [] (config/parse-entries "kein-at-zeichen"))))

(deftest parse-config-test
  (let [cfg (config/parse {:emails emails
                           :approvers "mama@example.com, oliver@example.com"
                           :notify "Sabine <sabine@example.com>"})]
    (is (= {"mama@example.com"   "Mama Beispiel"
            "oliver@example.com" "Oliver"
            "ben@example.com"    "ben"
            "anna@example.com"   "Anna B."}
           (:members cfg)))
    (is (= #{"mama@example.com" "oliver@example.com"} (:approvers cfg)))
    (is (= ["sabine@example.com"] (:notify cfg)))
    (is (= [] (:problems cfg))))
  (testing "an approver missing from the allowlist is a config error, not access"
    (let [cfg (config/parse {:emails "ben@example.com"
                             :approvers "mama@example.com, ben@example.com"
                             :notify "sabine@example.com"})]
      (is (= #{"ben@example.com"} (:approvers cfg)))
      (is (not (config/member? cfg "mama@example.com")))
      (is (not (config/approver? cfg "mama@example.com")))
      (is (some #(str/includes? % "mama@example.com") (:problems cfg)))))
  (testing "nothing configured"
    (let [cfg (config/parse {})]
      (is (= {} (:members cfg)))
      (is (= 3 (count (:problems cfg)))))))

(deftest allowlist-test
  (let [ctx {:fewo/emails emails :fewo/approvers "mama@example.com" :fewo/notify "s@example.com"}]
    (is (= #{"mama@example.com" "oliver@example.com" "ben@example.com" "anna@example.com"}
           (sites/allowed-emails ctx fewo/allowed-emails)))
    (testing "approvers outside FEWO_EMAILS cannot sign in"
      (is (not (contains? (sites/allowed-emails (assoc ctx :fewo/approvers "x@example.com")
                                                fewo/allowed-emails)
                          "x@example.com")))))
  (testing "the video site's plain-address parsing is unchanged"
    (is (= #{"a@b.de"} (sites/allowed-emails {:family/emails "A@b.de"} :family/emails)))))

(deftest auth-module-test
  (let [[[_ {[[_ recaptcha?]] :middleware}]] (:routes (sites/auth-module (:auth fewo/site)))]
    (testing "no reCAPTCHA on the site's sign-in"
      (is (false? recaptcha?)))))

(defn- get-req [host uri & {:as extra}]
  (merge {:headers {"host" host} :scheme :http :request-method :get :uri uri
          :euporious/dev-hosts? true
          :biff.ring/cookie-secret "AAAAAAAAAAAAAAAAAAAAAA=="}
         extra))

(deftest host-routing-test
  (let [handler (sites/handler [fewo/site])]
    (is (= 200 (:status (handler (get-req "fewo.localhost:8080" "/robots.txt")))))
    (is (= 404 (:status (handler (get-req "family.localhost:8080" "/robots.txt")))))
    (testing "the dev host only in dev"
      (is (= 404 (:status (handler (dissoc (get-req "fewo.localhost:8080" "/robots.txt")
                                           :euporious/dev-hosts?))))))
    (testing "the prod host"
      (let [resp (handler (dissoc (get-req "family.bickels-ferienwohnungen.de" "/robots.txt")
                                  :euporious/dev-hosts?))]
        (is (= 200 (:status resp)))
        (is (= "noindex, nofollow" (get-in resp [:headers "X-Robots-Tag"])))
        (is (str/includes? (get-in resp [:headers "Content-Security-Policy"]) "script-src 'none'"))))))

(deftest signed-out-test
  (let [handler (fewo/wrap-signed-in (fn [_] {:status 200}))]
    (with-redefs [fewo/current-user (constantly nil)]
      (testing "a mail link is remembered for after the sign-in"
        (let [id   "0b9a4d0e-6a43-4d58-9d8a-7d1f2f7c1a11"
              resp (handler {:request-method :get :uri (str "/aufenthalt/" id) :session {}})]
          (is (= 303 (:status resp)))
          (is (= "/?error=not-signed-in" (get-in resp [:headers "location"])))
          (is (= (str "/aufenthalt/" id) (get-in resp [:session :fewo/next])))))
      (testing "only known paths are remembered (no open redirect)"
        (is (nil? (:session (handler {:request-method :get :uri "//evil.example" :session {}}))))
        (is (nil? (:session (handler {:request-method :post :uri "/anfrage" :session {}}))))))
    (testing "after the sign-in, / sends the member to the remembered page once"
      (with-redefs [fewo/current-user (constantly {:id (random-uuid) :email "ben@example.com"})]
        (let [resp (fewo/home {:session {:uid 1 :fewo/next "/anfrage"}})]
          (is (= 303 (:status resp)))
          (is (= "/anfrage" (get-in resp [:headers "location"])))
          (is (= {:uid 1} (:session resp))))))))

(deftest copy-all-config-test
  (is (= ["susanne@example.com" "oliver@example.com"]
         (:copy-all (config/parse {:emails "susanne@example.com"
                                   :copy-all "Susanne <Susanne@example.com>, oliver@example.com"}))))
  (is (= [] (:copy-all (config/parse {})))))
