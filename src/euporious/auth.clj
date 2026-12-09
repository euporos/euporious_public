(ns euporious.auth
  "What biff.authenticate leaves to the application: looking users up, creating
  them, and the checks our sites add on top (see `euporious.sites/auth-module`)."
  (:require [clojure.tools.logging :as log]
            [com.biffweb.authenticate :as biff.auth]
            [com.biffweb.xtdb :as biff.xtdb]
            [tick.core :as tick]))

(defn email-valid?
  "biff.authenticate's default check (not part of its public API)."
  [_ctx email]
  (boolean (and (string? email)
                (re-matches #".+@.+\..+" email)
                (not (re-find #"\s" email)))))

(defn get-user-id
  ":biff.auth/get-user-id -- `email` arrives normalized (trimmed, lower case)."
  [ctx email]
  (-> (biff.xtdb/q ctx {:select [:xt/id] :from [:user] :where [:= :user/email email]})
      first
      :xt/id))

(defn create-user
  ":biff.auth/create-user. Runs synchronously and returns the id that goes into
  the session. The upsert on :user/email asserts uniqueness inside the
  transaction, so of two concurrent first sign-ins one transaction fails; both
  then read the id of the one user that exists."
  [ctx {:keys [email]}]
  (try
    (biff.xtdb/execute-tx ctx [[:biff/upsert :user [:user/email]
                                {:user/email     email
                                 :biff/on-insert {:user/joined-at (tick/zoned-date-time)}}]])
    (catch Exception e
      (log/warn e "create-user: transaction failed, looking the user up instead")))
  (get-user-id ctx email))

;; Users are never deleted, so a uid that was found once stays valid.
(defonce ^:private known-users (atom #{}))

(defn user-exists? [ctx uid]
  (or (contains? @known-users uid)
      (if (seq (biff.xtdb/q ctx {:select [:xt/id] :from [:user] :where [:= :xt/id uid]}))
        (do (swap! known-users conj uid) true)
        false)))

(defn wrap-existing-user
  "Treats a session whose :uid has no user document as signed out. Pages only
  check `(some? (:uid session))`, so without this a session cookie would outlive
  its user: e.g. cookies from before a database reset, should the
  COOKIE_SECRET rotation that goes with one ever be forgotten."
  [handler]
  (fn [{:keys [session] :as req}]
    (handler (if (and (some? (:uid session))
                      (not (user-exists? req (:uid session))))
               (update req :session dissoc :uid)
               req))))

(defn recaptcha-configured? [ctx]
  (boolean ((:biff.auth/captcha-configured? biff.auth/recaptcha-config) ctx)))
