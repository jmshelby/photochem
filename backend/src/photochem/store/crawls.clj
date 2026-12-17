(ns photochem.store.crawls
  "What the crawler remembers between runs: each region's passes per source, the boxes of the
   region it searched, who is crawling a source right now, and a record of every run.
   Times are timestamp strings (photochem.store.codec/instant-str), which sort as text."
  (:require [photochem.store.client :as client]
            [photochem.store.codec :as codec]
            [photochem.store.keys :as k]))

;; ------------------------------------------------------------------ a region's passes

(defn state [store region source]
  (client/get-item store (k/crawl-state region source)))

(defn update-state!
  "Sets fields of the state, creating it if needed. A nil value clears the field."
  [store region source changes]
  (client/update! store (k/crawl-state region source)
                  {:set (into {} (filter (comp some? val)) changes)
                   :remove (vec (keep (fn [[f v]] (when (nil? v) f)) changes))}))

;; ------------------------------------------------------------------ boxes of the region

(defn units
  "Every box the crawler has searched in a region for a source, by quadtree path."
  [store region source]
  (into {}
        (map (juxt :path identity))
        (client/query store (k/crawl-pk region source) {:prefix k/unit-prefix})))

(defn put-unit! [store region source {:keys [path] :as unit}]
  (client/put! store (merge unit (k/crawl-unit region source path))))

(defn delete-units!
  "Forgets how a region was split, for when its geometry changes."
  [store region source]
  (doseq [{:keys [path]} (vals (units store region source))]
    (client/delete! store (k/crawl-unit region source path))))

;; ------------------------------------------------------------------ one crawl of a source at a time

(defn acquire-lease!
  "Takes or renews the right to crawl source until `until`. Fails while someone else holds it.
   Returns whether owner holds it now."
  [store source owner now until]
  (try (client/update! store (k/lease source)
                       {:set {:owner owner :until (codec/instant-str until)}
                        :if [:or [:not-exists :PK] [:< :until (codec/instant-str now)] [:= :owner owner]]})
       true
       (catch clojure.lang.ExceptionInfo e
         (if (client/conflict? e) false (throw e)))))

(defn release-lease!
  "Gives the lease back, if owner still holds it."
  [store source owner]
  (try (client/delete! store (k/lease source) {:if [:= :owner owner]})
       (catch clojure.lang.ExceptionInfo e
         (when-not (client/conflict? e) (throw e)))))

;; ------------------------------------------------------------------ run records

(defn start-run!
  "run needs :id and :started_at."
  [store run]
  (client/put! store (merge run (k/run (:id run)) (k/run-index run)) {:if [:not-exists :PK]}))

(defn finish-run! [store id changes]
  (client/update! store (k/run id) {:set changes :if [:exists :PK]}))

(defn run-by-id [store id] (client/get-item store (k/run id)))

(defn latest-runs
  "The n most recently started runs, newest first."
  [store n]
  (let [ids (map :id (client/query store k/runs-pk {:index "GSI1" :desc? true :limit n}))
        runs (into {} (map (juxt :id identity)) (client/get-items store (map k/run ids)))]
    (mapv #(dissoc (runs %) :PK :SK :GSI1PK :GSI1SK) ids)))
