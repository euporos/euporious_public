(ns euporious.schema
  "Document schemas, one entry per attribute. `biff.xtdb/submit-tx` and
  `execute-tx` check every :put-docs/:patch-docs document against the registry
  (only the attributes listed here; unknown keys pass). Tables: `user`,
  `family-access`."
  (:require [com.biffweb.core :as biff.core]
            [tick.core :as tick]))

(def zdt [:fn tick/zoned-date-time?])

(def schema
  {:user/email      [:string {:max 1000}]
   :user/joined-at  zdt

   :family-access/user   :uuid
   :family-access/email  :string
   :family-access/tape   :string
   :family-access/action [:enum "view" "download"]
   :family-access/at     zdt})

(biff.core/register schema)
