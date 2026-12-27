(ns photochem.crawl.cli
  "The crawler from a terminal: clojure -M:crawl <command> [options]
     run         one wake-up of the crawler for a source, as the scheduled Lambda does
     status      what the crawler knows about a region: passes, boxes, recent runs
     mark-stale  take homes nobody has seen for a while off the market
   Locally it uses the emulator (docker compose run --rm crawler run --region parker); with
   PHOTOCHEM_STAGE=<stage> and AWS credentials it works on that stage's table."
  (:require [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [photochem.config :as config]
            [photochem.crawl.http :as http]
            [photochem.crawl.plan :as plan]
            [photochem.crawl.region :as region]
            [photochem.crawl.runner :as runner]
            [photochem.sources.registry :as registry]
            [photochem.store.codec :as codec]
            [photochem.store.crawls :as crawls]
            [photochem.store.table :as table]
            [photochem.system :as system]
            [photochem.util :as u])
  (:import (java.time Duration Instant)))

(def options
  [[nil "--region ID" "An area or group of areas.edn; defaults to config :crawl :region"]
   [nil "--source NAME" "A source of config :crawl :sources" :default "realtor"]
   [nil "--pass PASS" "inventory or changes, instead of whatever is due"
    :parse-fn keyword :validate [#{:inventory :changes} "must be inventory or changes"]]
   [nil "--minutes N" "Start no work after N minutes; defaults to config :crawl :run-minutes"
    :parse-fn u/parse-long*]
   [nil "--days N" "mark-stale: homes unseen for N days; defaults to config :crawl :stale-days"
    :parse-fn u/parse-long*]
   [nil "--fixture PATH" "run: replay a recorded source response instead of the network"]
   ["-h" "--help"]])

(def usage
  (str "Usage: crawler <run|status|mark-stale> [options]\n\n"
       "  run         one wake-up for --source in --region: whatever is due, or --pass\n"
       "  status      passes, boxes and recent runs of --region\n"
       "  mark-stale  take homes unseen for --days off the market\n"))

(defn- ago [^Instant now t]
  (if t
    (let [minutes (.toMinutes (Duration/between (Instant/parse t) now))]
      (cond (< minutes 120) (str minutes " min ago")
            (< minutes 2880) (str (quot minutes 60) " h ago")
            :else (str (quot minutes 1440) " days ago")))
    "never"))

(defn- run-cmd [{:keys [store config]} region {:keys [source pass minutes fixture]}]
  (let [settings (:crawl config)
        h (http/create settings)
        src (registry/create source {:config config :http h :fixture fixture})
        now (u/now)
        result (runner/run! {:store store :source src :region region :settings settings :http h :pass pass
                             :clock u/now
                             :deadline (.plus now (Duration/ofMinutes (or minutes (:run-minutes settings))))})]
    (pp/pprint result)
    (if (= "failed" (:outcome result)) 1 0)))

(defn- status-cmd [{:keys [store config]} region]
  (let [settings (:crawl config)
        now (u/now)
        quiet-since (codec/instant-str (.minus now (Duration/ofDays (dec (:stale-days settings)))))]
    (println (str "Region " (:id region) ": center " (:center region) ", " (:radius-km region) " km"))
    (doseq [src (keys (:sources settings))
            :let [st (crawls/state store (:id region) src)
                  units (vals (crawls/units store (:id region) src))
                  searched (remove :split units)
                  errors (filter :error searched)
                  quiet (plan/quiet-boxes units quiet-since)]]
      (println)
      (println (str src ":"))
      (if-not st
        (println "  never crawled")
        (do
          (println "  backfilled      " (if (:backfilled_at st) (str "yes, " (ago now (:backfilled_at st))) "no"))
          (println "  inventory       " (str "started " (ago now (:inventory_started_at st))
                                             (if (plan/inventory-open? st) ", still open" (str ", finished " (ago now (:inventory_finished_at st))))))
          (println "  synced          " (ago now (:synced_at st)))
          (when (:blocked_at st) (println "  blocked         " (ago now (:blocked_at st))))
          (println "  boxes           " (count searched) "searched," (count (filter :split units)) "split,"
                   (reduce + (keep :listings searched)) "listings in them")
          (doseq [u errors] (println "  box failing     " (pr-str (:path u)) (:error u) (ago now (:failed_at u))))
          (when (seq quiet)
            (println "  WARNING" (count quiet) "boxes without a successful inventory for"
                     (dec (:stale-days settings)) "days:" (str/join " " (map (comp pr-str :path) quiet)))))))
    (println)
    (println "Latest runs:")
    (doseq [r (crawls/latest-runs store 10)]
      (println " " (:started_at r) (:source r) (:region r) (:pass r) (:outcome r "running")
               (pr-str (:counts r)) (if-let [e (:error r)] (str "error: " e) "")))
    0))

(defn- mark-stale-cmd [{:keys [store config]} region {:keys [days]}]
  (let [settings (cond-> (:crawl config) days (assoc :stale-days days))]
    (println "Marked" (runner/mark-stale! {:store store :region region :settings settings :clock u/now})
             "homes off the market")
    0))

(defn run
  "Returns the exit code."
  [args]
  (let [{:keys [options arguments errors summary]} (cli/parse-opts args options)
        cmd (first arguments)
        cfg (config/load-config)
        region (region/region (or (:region options) (get-in cfg [:crawl :region])))]
    (cond
      (or (:help options) (nil? cmd)) (do (println usage) (println summary) (if cmd 0 2))
      errors (do (run! println errors) 2)
      (not (#{"run" "status" "mark-stale"} cmd)) (do (println "Unknown command" cmd) (println usage) 2)
      (nil? region) (do (println "Unknown region" (:region options)) 2)
      :else
      (let [sys (system/start cfg #{:store})]
        (try
          ;; the emulator forgets everything when it restarts
          (when (= "local" (:stage cfg)) (table/create! (:store sys)))
          (case cmd
            "run" (run-cmd sys region options)
            "status" (status-cmd sys region)
            "mark-stale" (mark-stale-cmd sys region options))
          (finally (system/stop sys)))))))

(defn -main [& args]
  (let [code (try (run args)
                  (catch Exception e
                    ;; integrant wraps the reason, such as the emulator not running
                    (binding [*out* *err*] (println (ex-message (last (take-while some? (iterate ex-cause e))))))
                    1))]
    (shutdown-agents)
    (System/exit code)))
