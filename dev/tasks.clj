(ns tasks
  "Entry point of `clj -M:dev <task>`: Biff's application tasks plus our own.
  Keep this namespace free of other requires (startup time); every task lives
  in its own namespace and is resolved when it runs."
  (:require [com.biffweb.run :as biff.run]
            [com.biffweb.tasks :as biff.tasks]))

(def tasks
  (-> biff.tasks/app-tasks
      ;; Biff's own deployment (Ubuntu server, Caddy, git push). Prod runs on
      ;; NixOS and is deployed with `nix run .#deploy-prod`, see CLAUDE.md.
      (dissoc "deploy" "prod-setup" "prod-logs" "prod-nrepl" "prod-restart")
      (merge {"dev"   {:task 'tasks.dev/dev
                       :doc  "Start the app in dev mode."}
              "init"  {:task 'tasks.init/init
                       :doc  "Create the directories the classpath expects."}
              "hello" {:task 'tasks.hello/hello
                       :doc  "Says 'Hello' (example of a custom task)."}})))

(defn -main [& args]
  (apply biff.run/main tasks args))
