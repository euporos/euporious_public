(ns euporious.schema
  "Document schemas, one entry per attribute. `biff.xtdb/submit-tx` and
  `execute-tx` check every :put-docs/:patch-docs document against the registry
  (only the attributes listed here; unknown keys pass). Tables: `user`,
  `family-access`, `stay` (euporious.fewo)."
  (:require [com.biffweb.core :as biff.core]
            [tick.core :as tick]))

(def zdt [:fn tick/zoned-date-time?])
(def local-date [:fn #(instance? java.time.LocalDate %)])

(def schema
  {:user/email      [:string {:max 1000}]
   :user/joined-at  zdt

   :family-access/user   :uuid
   :family-access/email  :string
   :family-access/tape   :string
   :family-access/action [:enum "view" "download"]
   :family-access/at     zdt

   ;; euporious.fewo: one stay in the family apartment. Dates are LocalDates,
   ;; [arrival, departure) in nights.
   :stay/apartment       :string
   :stay/arrival         local-date
   :stay/departure       local-date
   :stay/guests          [:int {:min 1 :max 50}]
   :stay/guest-names     [:string {:max 2000}]
   :stay/note            [:string {:max 4000}]
   :stay/status          [:enum "requested" "confirmed" "declined" "cancelled"]
   :stay/requester-name  [:string {:min 1 :max 200}]
   :stay/requester-email [:string {:max 1000}]
   :stay/requester-user  :uuid
   :stay/source          [:enum "family" "external"]
   :stay/created-at      zdt
   :stay/created-by      :uuid
   :stay/decided-by      :uuid
   :stay/decided-at      zdt
   :stay/decision-note   [:string {:max 4000}]
   :stay/cancelled-by    :uuid
   :stay/cancelled-at    zdt
   ;; one entry per notification mail and recipient; a resend appends
   :stay/mails           [:vector [:map
                                   [:kind :string]
                                   [:to :string]
                                   [:ok :boolean]
                                   [:at zdt]]]})

(biff.core/register schema)
