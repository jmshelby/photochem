(ns photochem.admin
  "admin purge --all | --run-tag TAG   — remove data (Mongo docs, photo files, queues)
   admin stats                         — counts and queue depths
   admin sweep                         — re-enqueue photos stuck >10 min (lost messages)
   admin mark-stale --days N           — active homes no crawl has seen for N days -> off_market"
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.tools.cli :as cli]
            [photochem.config :as config]
            [photochem.db :as db]
            [photochem.db.indexes :as indexes]
            [photochem.photos.store :as store]
            [photochem.photos.sweep :as sweep]
            [photochem.queue :as queue]
            [photochem.system :as system]))

(def queues [queue/download-queue (queue/classify-queue "fast") (queue/classify-queue "vlm")])

(defn- delete-tree! [^java.io.File f]
  (when (.exists f)
    (doseq [c (reverse (file-seq f))] (io/delete-file c true))))

(defn purge-all! [{:keys [mongo queue config]}]
  (doseq [c (conj indexes/collections :settings)] (db/drop-collection! mongo c))
  (indexes/ensure-indexes! mongo)
  (doseq [q queues] (queue/purge! queue q))
  (delete-tree! (io/file (get-in config [:photos :dir])))
  (println "Purged all data"))

(defn purge-tag! [{:keys [mongo config]} tag]
  (let [pids (mapv :_id (db/find-many mongo :properties {:run_tag tag} {:projection {:_id 1}}))
        photos (db/find-many mongo :photos {:property_id {:$in pids}} {:projection {:path 1 :sha256 1}})]
    (doseq [{:keys [path sha256]} photos
            :when path
            ;; only delete files no other photo still references
            :when (<= (db/count-docs mongo :photos {:sha256 sha256}) 1)]
      (io/delete-file (store/file-for (get-in config [:photos :dir]) path) true))
    (println "Removed"
             (db/delete-many! mongo :photos {:property_id {:$in pids}}) "photos,"
             (db/delete-many! mongo :source_listings {:property_id {:$in pids}}) "source listings,"
             (db/delete-many! mongo :properties {:_id {:$in pids}}) "properties for run tag" tag)))

(defn mark-stale! [{:keys [mongo]} days]
  (let [cutoff (.minus (java.time.Instant/now) (java.time.Duration/ofDays days))
        {:keys [modified]} (db/update-many! mongo :properties
                                            {:status "active" :last_seen {:$lt cutoff}}
                                            {:$set {:status "off_market"}})]
    (println "Marked" modified "properties off_market (not seen in" days "days)")))

(defn stats [{:keys [mongo queue]}]
  (let [group (fn [coll field] (into (sorted-map) (map (juxt :_id :n))
                                     (db/aggregate mongo coll [{:$group {:_id (str "$" field) :n {:$sum 1}}}])))]
    (pp/pprint {:properties (db/count-docs mongo :properties {})
                :comparable-properties (db/count-docs mongo :properties {:comparable_categories.2 {:$exists true}})
                :photos-by-status (group :photos "status")
                :photos-by-category (group :photos "classification.category")
                :sessions (db/count-docs mongo :sessions {})
                :queues (mapv #(queue/status queue %) queues)})))

(def options [[nil "--all" "Purge everything"]
              [nil "--days N" "Days for mark-stale" :default 3 :parse-fn parse-long] [nil "--run-tag TAG" "Purge one tagged run"] ["-h" "--help"]])

(defn run [[cmd & args]]
  (let [{:keys [options summary]} (cli/parse-opts args options)]
    (if (or (nil? cmd) (:help options))
      (do (println (:doc (meta (find-ns 'photochem.admin))) "\n" summary) 0)
      (system/with-system [sys (system/start (config/load-config) #{:mongo :queue})]
        (case cmd
          "purge" (cond (:all options) (purge-all! sys)
                        (:run-tag options) (purge-tag! sys (:run-tag options))
                        :else (println "purge needs --all or --run-tag"))
          "stats" (stats sys)
          "sweep" (println (sweep/sweep! sys {}))
          "mark-stale" (mark-stale! sys (:days options))
          (println "Unknown command" cmd))
        0))))
