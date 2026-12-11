(ns photochem.photos.downloader
  (:require [clojure.tools.cli :as cli]
            [clojure.tools.logging :as log]
            [photochem.classify.pipeline :as pipeline]
            [photochem.classify.route :as route]
            [photochem.config :as config]
            [photochem.crawl.http :as http]
            [photochem.db :as db]
            [photochem.photos.store :as store]
            [photochem.photos.sweep :as sweep]
            [photochem.queue :as queue]
            [photochem.sources.registry :as registry]
            [photochem.system :as system]
            [photochem.util :as u]))

(def dup-threshold 6)

(defn find-duplicate
  "Another already-downloaded photo of the same property with a near-identical perceptual hash."
  [mongo {:keys [_id property_id]} phash]
  (->> (db/find-many mongo :photos {:property_id property_id :phash {:$exists true} :_id {:$ne _id}
                                    :status {:$ne "duplicate"}}
                     {:projection {:phash 1 :source_labels 1}})
       (filter #(<= (store/hamming phash (:phash %)) dup-threshold))
       first))

(defn process!
  "Downloads one photo. Returns :downloaded | :duplicate | :skipped | :gone"
  [{:keys [mongo queue config]} sources http-client {:keys [photo_id]}]
  (let [photo (db/find-by-id mongo :photos photo_id)]
    (cond
      (nil? photo) :skipped
      (not= "pending_download" (:status photo)) :skipped
      :else
      (let [src (get sources (:source photo))
            url (if src ((requiring-resolve 'photochem.sources.protocol/photo-url) src (:source_url photo) :large)
                    (:source_url photo))
            resp (try (http/request http-client {:url url :as :byte-array})
                      (catch clojure.lang.ExceptionInfo e
                        (if (#{404 410} (:status (ex-data e))) ::gone (throw e))))]
        (if (= ::gone resp)
          (do (db/update-one! mongo :photos {:_id photo_id} {:$set {:status "failed" :error "gone"}})
              :gone)
          (let [^bytes bs (:body resp)
                img (store/read-image bs)
                sha (u/sha256-hex bs)
                phash (store/phash-hex img)
                rel (store/save! (get-in config [:photos :dir]) sha bs)
                dup (find-duplicate mongo photo phash)
                fields {:sha256 sha :phash phash :width (.getWidth img) :height (.getHeight img)
                        :path rel :bytes (alength bs) :downloaded_at (u/now)}]
            (if dup
              (do (db/update-one! mongo :photos {:_id photo_id}
                                  {:$set (assoc fields :status "duplicate" :duplicate_of (:_id dup))})
                  :duplicate)
              (let [lane (route/lane-for (pipeline/effective-config (:classify config) mongo) photo)]
                (db/update-one! mongo :photos {:_id photo_id} {:$set (assoc fields :status "downloaded" :lane lane)})
                (queue/publish! queue (queue/classify-queue lane) {:photo_id photo_id})
                :downloaded))))))))

(def options
  [[nil "--concurrency N" "Parallel consumers" :default 4 :parse-fn u/parse-long*]
   [nil "--max-messages N" "Exit after N messages (for tests)" :parse-fn u/parse-long*]
   ["-h" "--help"]])

(defn run [args]
  (let [{:keys [options errors summary]} (cli/parse-opts args options)]
    (cond
      (:help options) (do (println "photochem downloader [options]\n" summary) 0)
      errors (do (run! println errors) 2)
      :else
      (let [cfg (config/load-config)]
        (system/with-system [sys (system/start cfg #{:mongo :queue})]
          (let [h (http/create (assoc (:crawl cfg) :rate {:default 8.0}))
                sources (into {} (for [n ["realtor"]] [n (registry/create n {:config cfg :http h})]))
                stats (atom {})
                {:keys [done]} (queue/consume! (:queue sys) queue/download-queue
                                               (fn [msg]
                                                 (let [r (process! sys sources h msg)]
                                                   (swap! stats update r (fnil inc 0))))
                                               {:concurrency (:concurrency options)
                                                :max-messages (:max-messages options)
                                                :max-attempts (get-in cfg [:rabbit :max-attempts])})
                ;; long-running service: periodically re-enqueue photos whose message was lost
                stop-sweep (when-not (:max-messages options) (sweep/start-loop! sys (* 5 60 1000)))]
            @done
            (some-> stop-sweep (apply []))
            (log/info "Downloader finished" @stats)
            0))))))
