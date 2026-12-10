(ns euporious.fewo.calendar
  "The occupancy calendar (pure: stays in, hiccup out).

  Each day is split diagonally: the upper-left half is the night before (the
  morning, i.e. a departure), the lower-right half the night that starts on
  that day (the afternoon, i.e. an arrival). Changeover days therefore show
  two halves. Confirmed nights are filled, requested ones only tinted."
  (:require [clojure.string :as str]
            [euporious.fewo.fmt :as fmt])
  (:import [java.time DayOfWeek LocalDate YearMonth]))

(def ^:private status-rank {"confirmed" 2 "requested" 1})

(defn night-index
  "{date stay} for every night covered by an active stay. Where a confirmed
  and a requested stay share a night, the confirmed one wins."
  [stays]
  (reduce (fn [index {:stay/keys [arrival departure status] :as stay}]
            (if-not (status-rank status)
              index
              (reduce (fn [index ^LocalDate d]
                        (let [other (get index d)]
                          (if (and other (>= (status-rank (:stay/status other)) (status-rank status)))
                            index
                            (assoc index d stay))))
                      index
                      (take-while #(.isBefore ^LocalDate % departure)
                                  (iterate #(.plusDays ^LocalDate % 1) arrival)))))
          {}
          (sort-by :stay/arrival stays)))

(defn month-weeks
  "Weeks of `ym` (Monday first) as vectors of 7 LocalDates or nils."
  [^YearMonth ym]
  (let [first-day (.atDay ym 1)
        lead      (dec (.getValue (.getDayOfWeek first-day)))
        days      (concat (repeat lead nil)
                          (map #(.atDay ym %) (range 1 (inc (.lengthOfMonth ym)))))]
    (mapv (fn [week] (vec (take 7 (concat week (repeat nil)))))
          (partition-all 7 days))))

(defn day-info
  "What a day cell shows: the stay of the night before (:am) and of the
  night starting that day (:pm)."
  [index ^LocalDate d]
  {:am (get index (.minusDays d 1))
   :pm (get index d)})

(defn- status-class [stay]
  (case (:stay/status stay)
    "confirmed" "c"
    "requested" "r"
    nil))

(defn- stay-title [stay]
  (str (:stay/requester-name stay) ": " (fmt/short-span stay) " (" (fmt/status stay) ")"))

(defn- day-cell [index today ^LocalDate d]
  (let [{:keys [am pm]} (day-info index d)
        link-stay       (or pm am)
        classes         (cond-> ["day"]
                          (.isBefore d today)          (conj "past")
                          (= d today)                  (conj "today")
                          (#{DayOfWeek/SATURDAY DayOfWeek/SUNDAY} (.getDayOfWeek d)) (conj "weekend")
                          (status-class am)            (conj (str "am-" (status-class am)))
                          (status-class pm)            (conj (str "pm-" (status-class pm))))
        title           (->> [am pm] (remove nil?) distinct (map stay-title) (interpose "\n") (apply str))
        body            [[:span.half.am] [:span.half.pm] [:span.num (.getDayOfMonth d)]]]
    [:td {:class (str/join " " classes)}
     (if link-stay
       (into [:a {:href (str "/aufenthalt/" (:xt/id link-stay)) :title title}] body)
       (into [:span.cell] body))]))

(defn- month-stays
  "The active stays with at least one night in `ym`."
  [stays ^YearMonth ym]
  (let [start (.atDay ym 1)
        end   (.plusDays (.atEndOfMonth ym) 1)]
    (->> stays
         (filter #(status-rank (:stay/status %)))
         (filter (fn [{:stay/keys [arrival departure]}]
                   (and (.isBefore ^LocalDate arrival end) (.isAfter ^LocalDate departure start))))
         (sort-by :stay/arrival))))

(defn month-view [stays index today ^YearMonth ym]
  [:section.month
   [:h3 (fmt/month ym)]
   [:table.cal
    [:thead [:tr (for [d ["Mo" "Di" "Mi" "Do" "Fr" "Sa" "So"]] [:th d])]]
    [:tbody
     (for [week (month-weeks ym)]
       [:tr (for [d week]
              (if d (day-cell index today d) [:td.blank]))])]]
   (when-some [ms (seq (month-stays stays ym))]
     [:ul.month-stays
      (for [s ms]
        [:li {:class (str "st-" (status-class s))}
         [:a {:href (str "/aufenthalt/" (:xt/id s))}
          [:span.chip]
          [:span.who (:stay/requester-name s)]
          [:span.when (fmt/short-span s)]
          (when (= "requested" (:stay/status s)) [:span.tag "angefragt"])]])])])

(defn legend []
  [:p.legend
   [:span.item [:span.key.c] "bestätigt"]
   [:span.item [:span.key.r] "angefragt"]
   [:span.item [:span.key.x] "Wechseltag (halber Tag)"]])

(defn calendar
  "`months` months starting with the month of `today`."
  [stays ^LocalDate today months]
  (let [index (night-index stays)
        start (YearMonth/from today)]
    [:div.calendar
     (for [i (range months)]
       (month-view stays index today (.plusMonths start i)))]))
