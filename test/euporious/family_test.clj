(ns euporious.family-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [euporious.family :as family]
            [euporious.family.tapes :as tapes]
            [euporious.sites :as sites]))

(deftest parse-emails-test
  (is (= #{"a@b.de" "c@d.de"} (sites/parse-emails " A@b.de, c@d.de ,,")))
  (is (= #{"a@b.de" "c@d.de"} (sites/parse-emails "a@b.de c@d.de")))
  (is (= #{} (sites/parse-emails nil)))
  (is (= #{"x@y.de"} (sites/allowed-emails {:family/emails "x@y.de"} :family/emails)))
  (is (= #{"z@y.de"} (sites/allowed-emails {} #{"z@y.de"}))))

(defn- route-paths
  "All full paths in a Reitit route tree."
  [routes]
  (letfn [(walk [prefix x]
            (cond
              (and (vector? x) (string? (first x)))
              (let [path     (str prefix (first x))
                    children (remove map? (rest x))]
                (if (some sequential? children)
                  (mapcat #(walk path %) children)
                  [path]))
              (sequential? x) (mapcat #(walk prefix %) x)))]
    (set (walk "" routes))))

(deftest auth-module-test
  (let [module (sites/auth-module (:auth family/site))]
    (testing "biff.authenticate's routes, without its default sign-in page"
      (is (= #{"/_biff/auth/send-code" "/_biff/auth/verify-code" "/_biff/auth/signout"}
             (route-paths (:routes module)))))
    (testing "only :routes -- never :biff.ring/routes, which biff.ring would serve on every host"
      (is (= [:routes] (keys module))))))

(deftest captcha-setting-test
  (let [seen     (fn [recaptcha? ctx]
                   ((sites/wrap-captcha-setting :biff.auth/skip-captcha recaptcha?) ctx))
        keys-set {:biff.auth/recaptcha-secret "s" :biff.auth/recaptcha-site-key "k"}]
    (testing "sites with :recaptcha? false never ask for a captcha"
      (is (true? (seen false keys-set))))
    (testing "other sites do, once both keys are configured"
      (is (nil? (seen true keys-set)))
      (is (true? (seen true {})))
      (is (true? (seen true {:biff.auth/recaptcha-site-key "k"}))))))

(deftest formatting-test
  (is (= "3:04" (family/fmt-time 184.68)))
  (is (= "1:02:03" (family/fmt-time 3723)))
  (is (= "21 Min." (family/fmt-minutes 1231.32)))
  (is (= "11 Std. 24 Min." (family/fmt-total (* 60 684))))
  (is (= "48 Minuten" (family/fmt-total (* 60 48)))))

(deftest content-disposition-test
  (let [cd (family/content-disposition "02 Hochzeit Susanne-Toby Grünwald.mp4")]
    (is (str/includes? cd "filename=\"02 Hochzeit Susanne-Toby Gr_nwald.mp4\""))
    (is (str/includes? cd "filename*=UTF-8''02%20Hochzeit%20Susanne-Toby%20Gr%C3%BCnwald.mp4"))))

(deftest video-file-test
  (let [id (:id (first tapes/tapes))]
    (testing "unknown files are 404"
      (is (= 404 (:status (family/video-file {:path-params {:file "99.mp4"}}))))
      (is (= 404 (:status (family/video-file {:path-params {:file "../etc/passwd"}})))))
    (testing "prod hands the file to nginx"
      (let [resp (family/video-file {:path-params {:file (str id ".mp4")}
                                     :family/x-accel? true})]
        (is (= (str "/_video/" id ".mp4") (get-in resp [:headers "x-accel-redirect"])))
        (is (= "video/mp4" (get-in resp [:headers "content-type"])))
        (is (nil? (get-in resp [:headers "content-disposition"])))))
    (testing "signed-out requests never reach the file"
      (let [handler (family/wrap-signed-in-file (fn [_] {:status 200}))]
        (is (= 403 (:status (handler {:session {}}))))
        (is (= 200 (:status (handler {:session {:uid (random-uuid)}}))))))))

(deftest dev-range-test
  (let [f (java.io.File/createTempFile "family" ".bin")]
    (try
      (spit f "0123456789")
      (let [resp (family/serve-file-dev f "video/mp4" {} {:headers {"range" "bytes=2-5"}})]
        (is (= 206 (:status resp)))
        (is (= "bytes 2-5/10" (get-in resp [:headers "content-range"])))
        (is (= "2345" (slurp (:body resp)))))
      (let [resp (family/serve-file-dev f "video/mp4" {} {:headers {"range" "bytes=7-"}})]
        (is (= "789" (slurp (:body resp)))))
      (is (= 416 (:status (family/serve-file-dev f "video/mp4" {} {:headers {"range" "bytes=10-"}}))))
      (finally (.delete f)))))

(deftest signin-prefill-test
  (testing "?email= prefills the address field (QR codes on the cards)"
    (is (str/includes? (:body (family/signin-page {:params {:email "oma@example.de"}}))
                       "value=\"oma@example.de\"")))
  (testing "escaped, and no value attribute without the parameter"
    (is (str/includes? (:body (family/signin-page {:params {:email "\"><script>"}}))
                       "value=\"&quot;&gt;&lt;script&gt;\""))
    (is (not (str/includes? (:body (family/signin-page {:params {}})) "value=\"\"")))
    (is (not (re-find #"id=\"email\"[^>]*value=" (:body (family/signin-page {:params {}})))))))

(deftest family-host-routing-test
  (let [handler (sites/handler [family/site])]
    (is (= 404 (:status (handler {:headers {"host" "tobys-archiv.de"} :scheme :https
                                  :request-method :get :uri "/"}))))
    (testing "the dev host only in dev"
      (is (= 404 (:status (handler {:headers {"host" "family.localhost:8080"} :scheme :http
                                    :request-method :get :uri "/robots.txt"}))))
      (is (= 200 (:status (handler {:headers {"host" "family.localhost:8080"} :scheme :http
                                    :euporious/dev-hosts? true
                                    :biff.ring/cookie-secret "AAAAAAAAAAAAAAAAAAAAAA=="
                                    :request-method :get :uri "/robots.txt"})))))))

(deftest protokoll-admin-only-test
  (testing "signed-in family members who are not the admin get a 404"
    (with-redefs [family/user-email (constantly "susannemotz@gmx.de")]
      (is (= 404 (:status (family/protokoll-page {:session {:uid (random-uuid)}}))))
      (is (not (family/admin? {})))))
  (testing "only the admin address counts as admin"
    (with-redefs [family/user-email (constantly "services@olivermotz.com")]
      (is (family/admin? {})))))
