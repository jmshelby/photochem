(ns photochem.crawl.runner
  "One wake-up of the crawler for a region and a source: take the source's lease, decide
   what's due (photochem.crawl.plan), do it until the deadline, and record the run.
   Progress is saved after every box, so a wake-up that runs out of time leaves the rest
   to the next one. See docs/aws/iteration-2-crawler.md#design."
  (:refer-clojure :exclude [run!])
  (:require [clojure.tools.logging :as log]
            [photochem.crawl.http :as http]
            [photochem.crawl.plan :as plan]
            [photochem.crawl.region :as region]
            [photochem.sources.protocol :as p]
            [photochem.store :as store]
            [photochem.store.codec :as codec]
            [photochem.store.crawls :as crawls]
            [photochem.util :as u])
  (:import (java.time Duration Instant)
           (java.util.concurrent Callable ExecutionException ExecutorService Executors Future)))

(set! *warn-on-reflection* true)

;; ------------------------------------------------------------------ helpers

(defn- now-str [{:keys [clock]}] (codec/instant-str (clock)))

(defn- hours-before ^String [^Instant t hours]
  (codec/instant-str (.minus t (Duration/ofMinutes (long (* 60 hours))))))

(defn- past-deadline? [{:keys [clock ^Instant deadline]}]
  (not (.isBefore ^Instant (clock) deadline)))

(defn- tally! [{:keys [counts]} k n]
  (when (pos? n) (swap! counts update k (fnil + 0) n)))

(defn- root-cause ^Throwable [^Throwable e]
  (if (and (instance? ExecutionException e) (.getCause e)) (root-cause (.getCause e)) e))

(defn- in-parallel
  "(mapv f xs), n at a time on the run's threads."
  [{:keys [^ExecutorService pool]} f xs]
  (let [futures (mapv (fn [x] (.submit pool ^Callable (fn [] (f x)))) xs)]
    (try (mapv #(.get ^Future %) futures)
         (catch ExecutionException e (throw (root-cause e))))))

(defn- source-name [{:keys [source]}] (p/source-name source))

(defn- source-settings [{:keys [settings] :as ctx}]
  (get-in settings [:sources (source-name ctx)]))

;; ------------------------------------------------------------------ storing what a page said

(defn- upsert! [{:keys [store settings run-id] :as ctx} now listing]
  (try (store/upsert-listing! store listing {:max-photos (:max-photos settings) :now now :run-tag run-id})
       (catch Exception e
         (log/warn e "Skipped a listing that failed" (select-keys listing [:source :source-id]))
         (tally! ctx :failed 1)
         nil)))

(defn- store-entries!
  "Compares entries with what's stored: touches the unchanged homes, and fetches and stores the
   new and changed ones, and homes that had gone off the market."
  [{:keys [store source region] :as ctx} entries]
  (let [entries (plan/newest-per-home (filter #(region/inside? region (:location %)) entries))
        stored (store/source-listings store (p/source-name source) (map :source-id entries))
        {:keys [fetch same]} (plan/diff entries stored)
        now ((:clock ctx))
        touched (in-parallel ctx (fn [[e s]] [e (store/touch-property! store (:property_id s) now)]) same)
        back (into [] (keep (fn [[e prop]] (when (or (nil? prop) (= "off_market" (:status prop))) e))) touched)
        fetch (into fetch back)
        listings (if (seq fetch) (p/listings source fetch) [])
        results (remove nil? (in-parallel ctx #(upsert! ctx now %) listings))]
    (tally! ctx :entries (count entries))
    (tally! ctx :touched (- (count same) (count back)))
    (tally! ctx :back-on-market (count back))
    (tally! ctx :fetched (count fetch))
    (tally! ctx :missing (- (count fetch) (count listings)))
    (tally! ctx :created (count (filter :created? results)))
    (tally! ctx :updated (count (remove :created? results)))
    (tally! ctx :new-photos (reduce + (map (comp count :new-photo-ids) results)))
    (tally! ctx :removed-photos (reduce + (map (comp count :removed-photo-ids) results)))))

(defn- all-pages
  "Every entry of a box, and its total. Stops at the first page when the box is over limit."
  [page-fn limit]
  (loop [cursor nil acc []]
    (let [{:keys [total entries next]} (page-fn cursor)]
      (cond (and (nil? cursor) limit (> total limit)) {:total total :over? true}
            next (recur next (into acc entries))
            :else {:total total :entries (into acc entries)}))))

;; ------------------------------------------------------------------ removals

(defn mark-stale!
  "Takes homes for sale in the region off the market when nobody has seen them for stale-days,
   but only those with a source that completed an inventory of the region in that time.
   Returns how many it marked."
  [{:keys [store region settings clock]}]
  (let [cutoff (hours-before (clock) (* 24 (:stale-days settings)))
        fresh (into #{}
                    (keep (fn [s] (let [from (:inventory_complete_from (crawls/state store (:id region) s))]
                                    (when (and from (pos? (compare from cutoff))) s))))
                    (keys (:sources settings)))
        vouched? (fn [prop] (boolean (some (comp fresh :source) (:sources prop))))
        stale (store/stale-properties store (:center region) (* 1000 (:radius-km region)) cutoff)
        marked (count (filter #(store/mark-off-market! store (:id %) cutoff {:when vouched?}) stale))]
    (log/info "Marked" marked "of" (count stale) "unseen homes off the market in" (:id region)
              "(sources with a recent inventory:" (str fresh ")"))
    marked))

;; ------------------------------------------------------------------ passes

(defn- inventory!
  "Searches every box of the region not yet searched by this inventory. Returns the outcome."
  [{:keys [store region settings state] :as ctx} {:keys [resume?]}]
  (let [rid (:id region)
        src (source-name ctx)
        {:keys [box-limit]} (source-settings ctx)
        started (if resume?
                  (:inventory_started_at state)
                  (let [t (now-str ctx)] (crawls/update-state! store rid src {:inventory_started_at t}) t))
        units (atom (crawls/units store rid src))
        save! (fn [path changes]
                (let [u (merge (@units path) {:path path} changes)]
                  (crawls/put-unit! store rid src u)
                  (swap! units assoc path u)))
        searched? (fn [path] (let [done (:done_at (@units path))] (and done (not (neg? (compare done started))))))
        failed (atom 0)
        stop (atom nil)]
    (letfn [(visit [path]
              (let [box (region/box-at (:bbox region) path)]
                (cond
                  @stop nil
                  (not (region/touches? region box)) nil
                  (:split (@units path)) (doseq [c (region/children path)] (visit c))
                  (searched? path) nil
                  (past-deadline? ctx) (reset! stop :unfinished)
                  :else
                  (let [deep? (>= (count path) (:max-depth settings))
                        r (try (let [r (all-pages #(p/inventory-page (:source ctx) box %) (when-not deep? box-limit))]
                                 (when-not (:over? r) (store-entries! ctx (:entries r)))
                                 r)
                               (catch Exception e e))]
                    (cond
                      (and (instance? Exception r) (http/blocked? r))
                      (reset! stop :blocked)

                      (instance? Exception r)
                      (do (log/warn r "Box failed" path)
                          (swap! failed inc)
                          (save! path {:box box :error (ex-message r) :failed_at (now-str ctx)}))

                      (:over? r)
                      (do (save! path {:box box :split true :total (:total r)})
                          (doseq [c (region/children path)] (visit c)))

                      :else
                      (do (when (and deep? (> (:total r) box-limit))
                            (log/warn "Box" path "holds" (:total r) "homes, over the limit, at the deepest split"))
                          (tally! ctx :boxes 1)
                          (save! path {:box box :done_at (now-str ctx) :listings (:total r) :error nil :failed_at nil})))))))]
      (visit ""))
    (cond
      @stop @stop
      (pos? @failed) :unfinished
      :else
      (let [t (now-str ctx)]
        (crawls/update-state! store rid src (cond-> {:inventory_finished_at t :inventory_complete_from started :synced_at started}
                                              (nil? (:backfilled_at state)) (assoc :backfilled_at t)))
        (tally! ctx :marked-off-market (mark-stale! ctx))
        :done))))

(defn- newer-than? [version ^Instant cutoff]
  (try (.isAfter (Instant/parse version) cutoff)
       (catch Exception _ true)))

(defn- changes!
  "Pages the region newest change first, back to an hour before the last successful pass."
  [{:keys [store region settings state source] :as ctx}]
  (let [started (now-str ctx)
        cutoff (.minus (Instant/parse (:synced_at state)) (Duration/ofMinutes (long (:changes-overlap-minutes settings))))
        page-fn #(p/changes-page source (:bbox region) %)
        first-page (page-fn nil)]
    (if-not first-page
      :unsupported
      (let [[entries complete?]
            (loop [{:keys [entries next]} first-page acc []]
              (let [fresh (take-while #(newer-than? (:version %) cutoff) entries)
                    acc (into acc fresh)]
                (cond (or (nil? next) (< (count fresh) (count entries))) [acc true]
                      (past-deadline? ctx) [acc false]
                      :else (recur (page-fn next) acc))))]
        (store-entries! ctx entries)
        (if complete?
          (do (crawls/update-state! store (:id region) (source-name ctx) {:synced_at started}) :done)
          :unfinished)))))

;; ------------------------------------------------------------------ a wake-up

(defn due-opts
  "The options photochem.crawl.plan/due takes for the source named src."
  [settings src]
  (assoc (select-keys settings [:inventory-every-hours :changes-every-hours :blocked-wait-hours])
         :changes? (boolean (get-in settings [:sources src :changes?]))))

(defn run!
  "One wake-up. ctx:
     :store :source (a Source) :region (photochem.crawl.region/region) :settings (config :crawl)
     :clock (fn [] Instant) :deadline (Instant: no work starts after it)
     :http (optional, for request counts) :pass (optional :inventory | :changes, skips `due`)
   Returns the run record, or {:outcome :lease-held | :nothing-due}."
  [{:keys [store region settings clock deadline http pass] :as ctx}]
  (let [src (source-name ctx)
        owner (u/uuid)
        ^Instant now (clock)]
    (if-not (crawls/acquire-lease! store src owner now (.plus ^Instant deadline (Duration/ofMinutes 5)))
      (do (log/info "Someone else is crawling" src) {:outcome :lease-held})
      (let [pool (Executors/newFixedThreadPool (:parallel-upserts settings))]
        (try
          (let [state (crawls/state store (:id region) src)
                ctx (assoc ctx :state state :pool pool)
                due (if pass
                      {:pass pass :resume? (and (= :inventory pass) (plan/inventory-open? state))}
                      (plan/due state now (due-opts settings src)))]
            (if-not due
              (do (log/info "Nothing due for" src "in" (:id region)) {:outcome :nothing-due})
              (let [run {:id (u/time-id) :started_at (codec/instant-str now) :region (:id region) :source src
                         :pass (name (:pass due)) :resumed (boolean (:resume? due))}
                    ctx (assoc ctx :run-id (:id run) :counts (atom {}))
                    error (atom nil)
                    _ (crawls/start-run! store run)
                    _ (log/info "Starting" (:pass run) "pass of" src "in" (:id region) (if (:resume? due) "(resuming)" ""))
                    outcome (try (case (:pass due)
                                   :inventory (inventory! ctx due)
                                   :changes (changes! ctx))
                                 (catch Exception e
                                   (if (http/blocked? e)
                                     :blocked
                                     (do (log/error e "Run failed") (reset! error (ex-message e)) :failed))))
                    _ (when (= :blocked outcome)
                        (log/warn src "refuses our requests; waiting" (:blocked-wait-hours settings) "hours")
                        (crawls/update-state! store (:id region) src {:blocked_at (now-str ctx)}))
                    finished (u/remove-nils {:finished_at (now-str ctx) :outcome (name outcome) :counts @(:counts ctx)
                                             :requests (some-> http http/stats not-empty) :error @error})]
                (crawls/finish-run! store (:id run) finished)
                (log/info "Finished" (:pass run) "pass of" src ":" (name outcome) @(:counts ctx))
                (merge run finished))))
          (finally
            (.shutdown pool)
            (crawls/release-lease! store src owner)))))))
