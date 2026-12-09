(ns euporious
  (:require [clojure.tools.namespace.repl :as tn-repl]
            [com.biffweb.background :as biff.background]
            [com.biffweb.config :as biff.config]
            [com.biffweb.core :as biff.core]
            [com.biffweb.ring :as biff.ring]
            [com.biffweb.xtdb :as biff.xtdb]
            [euporious.decap-sites :as decap-sites]
            [euporious.family :as family]
            [euporious.fewo :as fewo]
            [euporious.middleware :as mid]
            [euporious.schema]
            [euporious.secrets :as secrets]
            [euporious.sites :as sites]
            [euporious.tv-archiv :as tv-archiv]
            [euporious.ui :as ui]
            [nrepl.cmdline :as nrepl-cmd])
  (:gen-class))

;; Every site this process serves, selected by exact Host match.
;; See euporious.sites for the shape of a site map.
(def sites
  [tv-archiv/site
   secrets/site
   decap-sites/site
   family/site
   fewo/site])

;; Biff's own modules. Start order below; biff.ring/module also merges the
;; system map into every request.
(def base-modules
  [(biff.config/module)
   (biff.xtdb/module)
   (biff.background/module)
   (biff.ring/module)])

(def start-order
  [:biff.config/module
   :biff.xtdb/module
   :biff.background/module
   :biff.ring/module])

;; Global module list: Biff takes background tasks and :biff.core/on-tx from
;; here. Routes are served per site by `handler`, never from this list -- the
;; feature modules keep their routes under :routes/:api-routes (not
;; :biff.ring/routes), so biff.ring never builds a handler of its own from them.
(def modules (sites/all-modules base-modules sites))

(def handler (-> (sites/handler sites)
                 mid/wrap-base-defaults))

;; Merged over what the modules' init functions return: our host-dispatching
;; handler replaces the one biff.ring/module compiles from :biff.ring/routes.
(def initial-system
  {:biff.ring/handler  #'handler
   :biff.ring/on-error #'ui/on-error})

(defonce system (atom {}))

(defn start []
  (reset! system (biff.core/start initial-system #'modules start-order))
  :started)

(defn stop []
  (biff.core/stop @system)
  (reset! system {})
  :stopped)

(defn -main [& _args]
  (java.util.TimeZone/setDefault (java.util.TimeZone/getTimeZone "UTC"))
  (start)
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable stop))
  ;; Blocks; the nREPL server runs in dev and in prod (localhost only).
  (nrepl-cmd/-main "--port" (str (:biff.tasks/nrepl-port @system))
                   "--middleware" (pr-str '[cider.nrepl/cider-middleware
                                            refactor-nrepl.middleware/wrap-refactor])))

(defn refresh
  "Restarts the system after reloading changed namespaces. Needed for what is
  captured at start: background tasks, the middleware chain, config.env."
  []
  (biff.core/stop @system)
  (tn-repl/refresh :after `start)
  :done)
