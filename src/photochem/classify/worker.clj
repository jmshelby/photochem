(ns photochem.classify.worker
  "Queue consumer for photo classification. Run as many of these as you like, on any
   machine that can reach RabbitMQ, Mongo and the API (or the shared photo volume).
   --lanes picks which work it takes: e.g. a GPU box can run only the `vlm` lane."
  (:require [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [clojure.tools.logging :as log]
            [photochem.classify.pipeline :as pipeline]
            [photochem.classify.registry :as registry]
            [photochem.config :as config]
            [photochem.queue :as queue]
            [photochem.system :as system]
            [photochem.util :as u]))

(def options
  [[nil "--lanes LANES" "Comma-separated lanes to consume" :default ["fast" "vlm"]
    :parse-fn #(str/split % #",")]
   [nil "--concurrency N" "Parallel consumers for model lanes (fast lane uses 2)" :default 1
    :parse-fn u/parse-long*]
   [nil "--max-messages N" "Exit after N messages per lane (for tests)" :parse-fn u/parse-long*]
   ["-h" "--help"]])

(defn start-consumers [sys classifiers {:keys [lanes concurrency max-messages]}]
  (let [stats (atom {})]
    {:stats stats
     :consumers
     (vec (for [lane lanes]
            (queue/consume! (:queue sys) (queue/classify-queue lane)
                            (fn [msg]
                              (let [r (pipeline/classify-photo! sys classifiers msg)]
                                (swap! stats update-in [lane r] (fnil inc 0))))
                            {:concurrency (if (= "fast" lane) (max 2 concurrency) concurrency)
                             :max-messages max-messages
                             :max-attempts (get-in sys [:config :rabbit :max-attempts] 3)})))}))

(defn run [args]
  (let [{:keys [options errors summary]} (cli/parse-opts args options)]
    (cond
      (:help options) (do (println "photochem classifier [options]\n" summary) 0)
      errors (do (run! println errors) 2)
      :else
      (let [cfg (config/load-config)]
        (system/with-system [sys (system/start cfg #{:mongo :queue})]
          (let [classifiers (registry/create-all (:classify cfg))
                {:keys [stats consumers]} (start-consumers sys classifiers options)]
            (log/info "Classifier worker started; lanes" (:lanes options)
                      "pipeline" (mapv :classifier (pipeline/effective-pipeline (:classify cfg) (:mongo sys))))
            (doseq [{:keys [done]} consumers] @done)
            (log/info "Classifier worker finished" @stats)
            0))))))
