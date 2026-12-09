(ns tasks.init
  (:require [clojure.java.io :as io]))

(def generated-dirs ["target/resources"])

(defn missing-dirs []
  (filterv #(not (.exists (io/file %))) generated-dirs))

(defn init
  "Create the directories the classpath expects.

   Replaces Biff's init task, which the dev task runs first. Biff's version
   also downloads prebuilt clj-kondo, cljfmt and tailwindcss binaries into
   target/bin whenever the ones on PATH do not have the exact configured
   versions; such binaries do not run on NixOS and the task then fails. The
   tools come from the flake's devShell instead."
  []
  (doseq [dir (missing-dirs)]
    (.mkdirs (io/file dir))))
