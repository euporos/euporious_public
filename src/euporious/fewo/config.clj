(ns euporious.fewo.config
  "Who may use the family booking site, read from config.env (pure parsing,
  plus a once-per-value log of configuration errors).

    FEWO_EMAILS     allowlist, comma-separated; `Name <email>` or a plain address
    FEWO_APPROVERS  who may confirm/decline; must also be in FEWO_EMAILS
    FEWO_NOTIFY     who learns about confirmed/cancelled stays (no login)
    FEWO_COPY_ALL   who gets a copy of every notification mail, also about
                    their own actions (one mail per address and event)"
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]))

(defn- clean-email [s]
  (some-> s str/trim str/lower-case not-empty))

(defn parse-entries
  "\"Anna Muster <anna@example.com>, bob@example.com\" ->
  [{:email \"anna@example.com\" :name \"Anna Muster\"} {:email \"bob@example.com\" :name nil}].
  Entries are separated by commas, semicolons or newlines; an entry without
  angle brackets may also hold several whitespace-separated plain addresses."
  [s]
  (into []
        (comp (map str/trim)
              (remove str/blank?)
              (mapcat (fn [entry]
                        (if-some [[_ name email] (re-matches #"(?s)(.*?)\s*<\s*([^<>\s]+)\s*>" entry)]
                          [{:email (clean-email email)
                            :name  (some-> name str/trim (str/replace #"^\"|\"$" "") str/trim not-empty)}]
                          (for [email (str/split entry #"\s+")]
                            {:email (clean-email email) :name nil}))))
              (filter (comp #(some-> % (str/includes? "@")) :email)))
        (str/split (or s "") #"[,;\n]")))

(defn local-part [email]
  (first (str/split email #"@")))

(defn display-name
  "The configured name, else the local part of the address."
  [{:keys [email name]}]
  (or name (local-part email)))

(defn parse
  "Config values (strings or nil) -> the site's view of them.

    :members    {email display-name} — who may sign in
    :approvers  set of emails that are approvers *and* members
    :notify     vector of emails (Sabine), :notify-names their display names
    :copy-all   vector of emails that get a copy of every notification mail
    :problems   human-readable configuration errors"
  [{:keys [emails approvers notify copy-all]}]
  (let [members    (into {} (map (juxt :email display-name)) (parse-entries emails))
        approvers* (into #{} (map :email) (parse-entries approvers))
        notify*    (parse-entries notify)
        notify     (into [] (comp (map :email) (distinct)) notify*)
        missing    (remove members approvers*)]
    {:members   members
     :approvers (into #{} (filter members) approvers*)
     :notify    notify
     :notify-names (into [] (comp (map display-name) (distinct)) notify*)
     :copy-all  (into [] (comp (map :email) (distinct)) (parse-entries copy-all))
     :problems  (cond-> []
                  (empty? members)
                  (conj "FEWO_EMAILS ist leer: niemand kann sich anmelden.")

                  (seq missing)
                  (conj (str "FEWO_APPROVERS enthält Adressen, die nicht in FEWO_EMAILS stehen "
                             "(sie bekommen KEINEN Zugang und keine Freigaberechte): "
                             (str/join ", " (sort missing))))

                  (empty? (filter members approvers*))
                  (conj "FEWO_APPROVERS: kein gültiger Freigeber, Anfragen kann niemand bestätigen.")

                  (empty? notify)
                  (conj "FEWO_NOTIFY ist leer: bestätigte Aufenthalte werden niemandem gemeldet."))}))

(defonce ^:private logged (atom #{}))

(defn- log-problems! [raw problems]
  (when (and (seq problems) (not (contains? @logged raw)))
    (swap! logged conj raw)
    (doseq [p problems]
      (log/error "fewo config:" p))))

(defn from-ctx
  "The parsed config from the system/request map. Configuration errors are
  logged once per distinct set of values (config.env is only read at startup)."
  [ctx]
  (let [raw {:emails    (:fewo/emails ctx)
             :approvers (:fewo/approvers ctx)
             :notify    (:fewo/notify ctx)
             :copy-all  (:fewo/copy-all ctx)}
        cfg (parse raw)]
    (log-problems! raw (:problems cfg))
    cfg))

(defn member? [cfg email] (contains? (:members cfg) email))
(defn approver? [cfg email] (contains? (:approvers cfg) email))
(defn member-name [cfg email] (get-in cfg [:members email]))
