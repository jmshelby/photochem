(ns photochem.crawl.cli
  (:require [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [clojure.tools.logging :as log]
            [photochem.config :as config]
            [photochem.crawl.http :as http]
            [photochem.crawl.runner :as runner]
            [photochem.sources.registry :as registry]
            [photochem.system :as system]
            [photochem.util :as u]))

(def options
  [[nil "--source NAMES" "Comma-separated sources" :default ["realtor"]
    :parse-fn #(str/split % #",")]
   [nil "--area ID" "Area or group id from areas.edn (e.g. denver-metro, parker)"]
   [nil "--location TEXT" "Free-text location, e.g. \"Parker, CO\""]
   [nil "--zip ZIPS" "Comma-separated zip codes" :parse-fn #(str/split % #",")]
   [nil "--bbox W,S,E,N" "Bounding box (sources that support it)"
    :parse-fn #(mapv u/parse-double* (str/split % #","))]
   [nil "--limit-listings N" "Stop after N listings in total" :parse-fn u/parse-long*]
   [nil "--per-area-limit N" "At most N listings per area/query" :parse-fn u/parse-long*]
   [nil "--max-photos-per-listing N" "Keep at most N photos per listing (interiors preferred)" :parse-fn u/parse-long*]
   [nil "--rate RPS" "Override requests/second for every host" :parse-fn u/parse-double*]
   [nil "--fixture PATH" "Replay recorded source responses (no network)"]
   [nil "--tag TAG" "Run tag stored on every new document (for purge --run-tag)"]
   [nil "--dry-run" "Fetch and parse only; write nothing"]
   [nil "--no-enqueue" "Store listings/photos but don't enqueue downloads"]
   ["-h" "--help"]])

(defn run [args]
  (let [{:keys [options errors summary]} (cli/parse-opts args options)]
    (cond
      (:help options) (do (println "photochem crawler [options]\n" summary) 0)
      errors (do (run! println errors) 2)
      (not (some options [:area :location :zip :bbox]))
      (do (println "One of --area, --location, --zip or --bbox is required\n" summary) 2)
      :else
      (let [cfg (cond-> (config/load-config)
                  (:rate options) (assoc-in [:crawl :rate] {:default (:rate options)}))
            components (if (:dry-run options) #{} (cond-> #{:mongo} (not (:no-enqueue options)) (conj :queue)))]
        (system/with-system [sys (system/start cfg components)]
          (let [h (http/create (:crawl cfg))
                sources (mapv #(registry/create (if (:fixture options) "fixture" %)
                                                {:config cfg :http h :fixture (:fixture options)})
                              (:source options))
                summary (runner/crawl! sys sources (runner/queries options)
                                       {:limit-listings (:limit-listings options)
                                        :per-area-limit (:per-area-limit options)
                                        :max-photos (:max-photos-per-listing options)
                                        :dry-run? (:dry-run options)
                                        :no-enqueue? (:no-enqueue options)
                                        :run-tag (:tag options)})]
            (log/info "Crawl summary" summary)
            (println (u/->json summary))
            0))))))
