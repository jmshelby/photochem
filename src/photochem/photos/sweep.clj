(ns photochem.photos.sweep
  "Safety net for lost queue messages: photos stuck in pending_download/downloaded are
   re-enqueued, but only when their queue is empty (so a long backlog isn't duplicated).
   Handlers are idempotent, so an occasional double message is harmless."
  (:require [clojure.tools.logging :as log]
            [photochem.db :as db]
            [photochem.queue :as queue]))

(defn- idle? [q qname] (zero? (:ready (queue/status q qname))))

(defn sweep!
  "Returns {:downloads n :classify n}."
  [{:keys [mongo queue]} {:keys [older-than-ms] :or {older-than-ms (* 10 60 1000)}}]
  (let [cutoff (.minusMillis (java.time.Instant/now) older-than-ms)
        stale {:$or [{:requeued_at {:$exists false}} {:requeued_at {:$lt cutoff}}]}
        requeue! (fn [photos qname-fn]
                   (doseq [{:keys [_id] :as p} photos]
                     (queue/publish! queue (qname-fn p) {:photo_id _id})
                     (db/update-one! mongo :photos {:_id _id} {:$set {:requeued_at (java.time.Instant/now)}}))
                   (count photos))
        downloads (if (idle? queue queue/download-queue)
                    (requeue! (db/find-many mongo :photos
                                            {:$and [{:status "pending_download" :created_at {:$lt cutoff}} stale]}
                                            {:projection {:_id 1} :limit 5000})
                              (constantly queue/download-queue))
                    0)
        classify (reduce + (for [lane ["fast" "vlm"]
                                 :when (idle? queue (queue/classify-queue lane))]
                             (requeue! (db/find-many mongo :photos
                                                     {:$and [{:status "downloaded" :lane lane
                                                              :downloaded_at {:$lt cutoff}} stale]}
                                                     {:projection {:_id 1} :limit 5000})
                                       (constantly (queue/classify-queue lane)))))]
    (when (pos? (+ downloads classify))
      (log/warn "Re-enqueued stuck photos" {:downloads downloads :classify classify}))
    {:downloads downloads :classify classify}))

(defn start-loop!
  "Runs sweep! every interval-ms on a daemon thread; returns a stop fn."
  [sys interval-ms]
  (let [running (atom true)
        t (doto (Thread. ^Runnable
                 (fn []
                   (while @running
                     (try (Thread/sleep (long interval-ms))
                          (when @running (sweep! sys {}))
                          (catch InterruptedException _ (reset! running false))
                          (catch Exception e (log/warn e "Sweep failed"))))))
            (.setDaemon true) (.setName "photo-sweeper") .start)]
    (fn [] (reset! running false) (.interrupt t))))
