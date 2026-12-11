(ns photochem.crawl.runner
  (:require [clojure.tools.logging :as log]
            [photochem.areas :as areas]
            [photochem.db :as db]
            [photochem.merge :as merge]
            [photochem.queue :as queue]
            [photochem.sources.protocol :as p]
            [photochem.util :as u]))

(defn queries
  "CLI options -> seq of {:label :kind :query}."
  [{:keys [area location zip bbox]}]
  (concat
   (when area
     (or (seq (for [[id a] (areas/resolve-areas area)]
                {:label id :kind :location
                 :query {:location (:location a) :center (:center a) :radius-km (:radius-km a)}}))
         (throw (ex-info (str "Unknown area " area) {}))))
   (when location [{:label location :kind :location :query {:location location}}])
   (for [z zip] {:label z :kind :zip :query {:zip z}})
   (when bbox [{:label "bbox" :kind :bbox :query {:bbox bbox}}])))

(defn crawl!
  "sys: {:mongo :queue}. sources: seq of Source. Returns a summary map."
  [{:keys [mongo queue]} sources qs {:keys [limit-listings per-area-limit max-photos dry-run?
                                            no-enqueue? run-tag]}]
  (let [run-id (u/uuid)
        started (u/now)
        stats (atom {:listings 0 :new-properties 0 :new-photos 0 :enqueued 0 :errors 0 :by-query {}})
        remaining (atom limit-listings)]
    (when-not dry-run?
      (db/insert-one! mongo :crawl_runs (u/remove-nils {:_id run-id :started_at started :run_tag run-tag
                                                        :sources (mapv p/source-name sources)
                                                        :queries (mapv :label qs) :status "running"})))
    (doseq [src sources
            {:keys [label kind query]} qs
            :while (or (nil? @remaining) (pos? @remaining))]
      (if-not (p/supports? src kind)
        (log/info (p/source-name src) "does not support" kind "queries; skipping" label)
        (let [limit (some->> [per-area-limit @remaining] (remove nil?) seq (apply min))]
          (log/info "Crawling" (p/source-name src) label (when limit (str "(limit " limit ")")))
          (try
            (doseq [listing (p/search src query {:limit limit})]
              (swap! stats update :listings inc)
              (swap! stats update-in [:by-query label] (fnil inc 0))
              (some-> remaining (swap! #(some-> % dec)))
              (if dry-run?
                (when (= 1 (:listings @stats))
                  (log/info "First listing:" (dissoc listing :photos :description) "photos:" (count (:photos listing))))
                (try
                  (let [{:keys [created? new-photo-ids]} (merge/upsert-listing! mongo listing {:run-tag run-tag :max-photos max-photos})]
                    (when created? (swap! stats update :new-properties inc))
                    (swap! stats update :new-photos + (count new-photo-ids))
                    (when-not no-enqueue?
                      (doseq [pid new-photo-ids]
                        (queue/publish! queue queue/download-queue {:photo_id pid}))
                      (swap! stats update :enqueued + (count new-photo-ids))))
                  (catch Exception e
                    (swap! stats update :errors inc)
                    (log/warn e "Failed to store listing" (:source listing) (:source-id listing))))))
            (catch Exception e
              (swap! stats update :errors inc)
              (log/error e "Crawl of" label "failed")))
          (log/info "Done" label (get-in @stats [:by-query label] 0) "listings"))))
    (let [summary (assoc @stats :run-id run-id :seconds (quot (- (System/currentTimeMillis) (.toEpochMilli started)) 1000))]
      (when-not dry-run?
        (db/update-one! mongo :crawl_runs {:_id run-id}
                        {:$set {:status "finished" :finished_at (u/now) :stats (dissoc summary :run-id)}}))
      summary)))
