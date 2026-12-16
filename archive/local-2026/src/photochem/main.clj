(ns photochem.main
  "Single entrypoint; the first argument picks the process role."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:gen-class))

(def roles
  {"api"        'photochem.api.server/run
   "crawler"    'photochem.crawl.cli/run
   "downloader" 'photochem.photos.downloader/run
   "classifier" 'photochem.classify.worker/run
   "classify"   'photochem.classify.cli/run
   "admin"      'photochem.admin/run})

(defn usage []
  (str "usage: photochem <role> [options]\n\nroles:\n  "
       (str/join "\n  " (sort (keys roles)))
       "\n\nRun `photochem <role> --help` for role options."))

(defn -main [& [role & args]]
  (if-let [sym (get roles role)]
    (try
      (let [code ((requiring-resolve sym) args)]
        (shutdown-agents)
        (System/exit (if (integer? code) code 0)))
      (catch Throwable t
        (log/error t "Fatal error in role" role)
        (System/exit 1)))
    (do (println (usage))
        (System/exit (if (#{"-h" "--help" nil} role) 0 2)))))
