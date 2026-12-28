(ns photochem.aws.handlers.crawl
  "Lambda: one wake-up of the crawler (photochem.crawl.runner), as the prod schedule sends it
   in a short window every day. Its input, every key optional:
     {\"source\": a source of config :crawl :sources, default realtor
      \"region\": an area or group of areas.edn    default config :crawl :region
      \"pass\":   \"inventory\" | \"changes\"        instead of whatever is due
      \"dry_run\": true                             say what's due, crawl nothing
      \"rollup\": true}                             crawl nothing, but recompute which rooms the
                                                  region's stored homes can be compared in. Needed
                                                  once after the rules change: a crawl only does it
                                                  for homes that changed
   It returns the run record. A failed run is also thrown, so Lambda counts it as an error."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [photochem.crawl.http :as http]
            [photochem.crawl.plan :as plan]
            [photochem.crawl.region :as region]
            [photochem.crawl.runner :as runner]
            ;; every source: compiled ahead of time with the handler; the registry only resolves them
            [photochem.sources.realtor]
            [photochem.sources.registry :as registry]
            [photochem.store :as store]
            [photochem.store.crawls :as crawls]
            [photochem.system :as system]
            [photochem.util :as u])
  (:import (com.amazonaws.services.lambda.runtime Context)
           (java.io InputStream OutputStream)
           (java.net.http HttpClient)
           (java.time Duration Instant))
  (:gen-class
   :implements [com.amazonaws.services.lambda.runtime.RequestStreamHandler]
   :init init))

(set! *warn-on-reflection* true)

(def ^:private sys (delay (system/start #{:store})))

(defn deadline
  "No work starts after it: two minutes before the Lambda times out, to finish the box at
   hand and record the run."
  ^Instant [^Instant now remaining-ms]
  (.minus (.plusMillis now (long remaining-ms)) (Duration/ofMinutes 2)))

(defn- options [{:keys [config]} {:keys [source region pass]}]
  (let [settings (:crawl config)
        src (or source "realtor")
        region-id (or region (:region settings))
        pass (some-> pass keyword)]
    (when-not (contains? (:sources settings) src)
      (throw (ex-info (str "Unknown source " src) {:known (keys (:sources settings))})))
    (when-not (contains? #{nil :inventory :changes} pass)
      (throw (ex-info (str "pass must be inventory or changes, not " (name pass)) {})))
    {:src src :pass pass
     :region (or (region/region region-id) (throw (ex-info (str "Unknown region " region-id) {})))}))

(defn- rollup
  "Safe to repeat. :left counts the homes there was no time for."
  [{:keys [store config]} {:keys [id center radius-km]} ^Instant deadline]
  (let [homes (store/homes-for-sale store center (* 1000 radius-km))
        results (->> homes
                     (partition-all 200)
                     (mapcat (fn [batch]
                               (if (.isBefore ^Instant (u/now) deadline)
                                 (doall (pmap #(store/refresh-comparable! store (:id %)) batch))
                                 (repeat (count batch) :left))))
                     frequencies)]
    {:ok true :stage (:stage config) :region id
     :homes (count homes) :updated (:updated results 0) :left (:left results 0)}))

(defn crawl
  "Handles one input (parsed JSON, keyword keys) at `now`, with remaining-ms of the Lambda left."
  [{:keys [store config] :as sys} input ^Instant now remaining-ms]
  (let [{:keys [src region pass]} (options sys input)
        settings (:crawl config)]
    (cond
      (:rollup input)
      (rollup sys region (deadline now remaining-ms))

      (:dry_run input)
      (let [due (plan/due (crawls/state store (:id region) src) now (runner/due-opts settings src))]
        {:ok true :stage (:stage config) :region (:id region) :source src
         :due (when due {:pass (name (:pass due)) :resume (boolean (:resume? due))})})
      ;; a client per call, so no connection or rate limit is kept in the snapshot or between runs
      :else
      (let [h (http/create settings)]
        (try
          (let [result (runner/run! {:store store :region region :settings settings :http h :pass pass
                                     :source (registry/create src {:config config :http h})
                                     :clock u/now :deadline (deadline now remaining-ms)})]
            (log/info "Crawl" src (:id region) "->" (u/->json result))
            (when (= "failed" (:outcome result))
              (throw (ex-info (str "Crawl failed: " (:error result)) {:run (:id result)})))
            result)
          (finally (.close ^HttpClient (:client h))))))))

(defn read-input [^InputStream in]
  (let [s (slurp in)]
    (if (str/blank? s) {} (u/<-json s))))

(defn handle [sys in ^OutputStream out remaining-ms]
  (let [result (crawl sys (read-input in) (u/now) remaining-ms)]
    (.write out (.getBytes ^String (u/->json result) "UTF-8"))))

(defn -init
  "Lambda creates the handler before SnapStart takes its snapshot. A dry run here loads
   everything a wake-up uses and reads the table, without crawling."
  []
  (crawl @sys {:dry_run true} (u/now) (* 15 60 1000))
  [[] nil])

(defn -handleRequest [_ in out ^Context context]
  (handle @sys in out (.getRemainingTimeInMillis context)))
