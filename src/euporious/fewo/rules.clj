(ns euporious.fewo.rules
  "Booking rules for the family apartment, as pure functions (no database).

  A stay is a map with at least :stay/arrival, :stay/departure (LocalDates)
  and :stay/status. Stays are half-open intervals [arrival, departure): the
  departure day can be the next stay's arrival day (changeover)."
  (:import [java.time LocalDate ZoneId]
           [java.time.temporal ChronoUnit]))

(def berlin (ZoneId/of "Europe/Berlin"))

(defn today
  "Today's date in Europe/Berlin (the server runs in UTC)."
  ^LocalDate []
  (LocalDate/now berlin))

(defn nights [{:stay/keys [^LocalDate arrival ^LocalDate departure]}]
  (.between ChronoUnit/DAYS arrival departure))

(defn overlaps?
  "Do two stays share at least one night?"
  [{a1 :stay/arrival d1 :stay/departure} {a2 :stay/arrival d2 :stay/departure}]
  (and (.isBefore ^LocalDate a1 d2)
       (.isBefore ^LocalDate a2 d1)))

(defn active?
  "Requested and confirmed stays occupy the calendar; declined and cancelled
  ones are gone."
  [{:stay/keys [status]}]
  (contains? #{"requested" "confirmed"} status))

(defn others-overlapping
  "Stays with `status` that overlap `stay`, excluding `stay` itself."
  [stay stays status]
  (->> stays
       (filter #(= status (:stay/status %)))
       (remove #(and (:xt/id stay) (= (:xt/id stay) (:xt/id %))))
       (filter #(overlaps? stay %))
       (sort-by :stay/arrival)))

;;; New requests -----------------------------------------------------------------

(defn request-errors
  "Problems that block a new request, as keywords (the UI words them):

    :dates-missing        arrival or departure missing/unparseable
    :departure-not-after  departure is not after arrival
    :arrival-in-past      arrival before `today`
    :guests               number of people missing or < 1
    :overlaps-confirmed   collides with a confirmed stay"
  [{:stay/keys [arrival departure guests] :as stay} stays today]
  (cond-> []
    (not (and arrival departure))
    (conj :dates-missing)

    (and arrival departure (not (.isAfter ^LocalDate departure arrival)))
    (conj :departure-not-after)

    (and arrival (.isBefore ^LocalDate arrival today))
    (conj :arrival-in-past)

    (not (and (integer? guests) (pos? guests)))
    (conj :guests)

    (and arrival departure (.isAfter ^LocalDate departure arrival)
         (seq (others-overlapping stay stays "confirmed")))
    (conj :overlaps-confirmed)))

(defn request-warnings
  "Pending requests the new one overlaps. They only warn, they do not block."
  [stay stays]
  (others-overlapping stay stays "requested"))

;;; Status changes ---------------------------------------------------------------

;; [from to] -> who may do it
(def transitions
  {["requested" "confirmed"] #{:approver}
   ["requested" "declined"]  #{:approver}
   ["requested" "cancelled"] #{:approver :requester}   ; "withdraw"
   ["confirmed" "cancelled"] #{:approver :requester}})

(defn roles
  "The roles `user` ({:id :email :approver?}) has for `stay`. The requester is
  matched by user id, or by address for stays entered on someone's behalf."
  [{:keys [id email approver?]} {:stay/keys [requester-user requester-email]}]
  (cond-> #{}
    approver? (conj :approver)
    (or (and id (= id requester-user))
        (and email (= email requester-email))) (conj :requester)))

(defn may-transition? [stay to roles]
  (boolean (some roles (get transitions [(:stay/status stay) to]))))

(defn actions
  "What `roles` may do with `stay`: a subset of #{:confirm :decline :withdraw :cancel}."
  [stay roles]
  (let [status (:stay/status stay)]
    (cond-> #{}
      (may-transition? stay "confirmed" roles) (conj :confirm)
      (may-transition? stay "declined" roles)  (conj :decline)
      (and (= "requested" status) (may-transition? stay "cancelled" roles)) (conj :withdraw)
      (and (= "confirmed" status) (may-transition? stay "cancelled" roles)) (conj :cancel))))

(defn confirm-check
  "Can `stay` be confirmed given all `stays`? Returns
  {:error kw-or-nil, :blocking [confirmed overlaps], :to-decline [requested overlaps]}.
  Confirming declines the overlapping pending requests in the same step."
  [stay stays]
  (let [blocking (others-overlapping stay stays "confirmed")]
    {:error      (cond
                   (not= "requested" (:stay/status stay)) :not-requested
                   (seq blocking)                         :overlaps-confirmed)
     :blocking   blocking
     :to-decline (others-overlapping stay stays "requested")}))
