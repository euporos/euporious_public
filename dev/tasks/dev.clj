(ns tasks.dev
  (:require [tasks.init :as init]))

(defn dev
  "Start the app in dev mode.

   Biff's dev task, with one difference: when a classpath directory is missing
   (fresh clone, or after deleting target/), Biff creates it and starts itself
   again with the :run alias. That alias is called :dev here, so the restart is
   done by this wrapper instead. (A directory that does not exist when the JVM
   starts is not picked up by the classpath later.)"
  []
  (if (seq (init/missing-dirs))
    (do (init/init)
        (-> (ProcessBuilder. ["clojure" "-M:dev" "dev"])
            (.inheritIO)
            (.start)
            (.waitFor)))
    ((requiring-resolve 'com.biffweb.tasks/dev))))
