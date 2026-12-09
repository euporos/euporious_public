;; A scratch space for inspecting things with the REPL.
;;
;; `clj -M:dev dev` starts an nREPL server on NREPL_PORT (default 7888); connect
;; your editor to it (e.g. cider-connect) instead of jacking in.
(ns repl
  (:require [com.biffweb.config :as biff.config]
            [com.biffweb.xtdb :as biff.xtdb]
            [euporious :as main]))

;; Only for the REPL. Application code gets the system map from its caller:
;; biff.ring merges it into every request, background tasks receive it.
(defn get-ctx []
  @main/system)

(defn config
  "The parsed config for a profile (\"dev\", \"prod\"), without starting anything."
  [profile]
  ((:biff.core/start (biff.config/module)) {:biff.config/profile profile}))

(comment
  ;; Changes are evaluated whenever you save a file. Call this after changing
  ;; what is captured at start: main/initial-system, the middleware chain,
  ;; background tasks, config.env or deps.edn.
  (main/refresh)

  (sort (keys (get-ctx)))

  ;; Secrets are delays: (force (:smtp/pass (config "dev")))
  (keys (config "prod"))

  ;; Query the database (HoneySQL map or SQL string)
  (biff.xtdb/q (get-ctx) {:select [:xt/id :user/email :user/joined-at] :from [:user]})
  (biff.xtdb/q (get-ctx) "select * from \"family-access\" order by \"family-access$at\" desc limit 20")

  ;; Sign-in codes waiting to be entered live in biff.xtdb's key-value table.
  ((:biff.core/kv-list (get-ctx)) (get-ctx) :biff.auth/signin))
