(ns photochem.crawl.plan
  "Pure decisions of the crawler: what a wake-up should do, and which listings need their
   details fetched. Times are timestamp strings (photochem.store.codec/instant-str)."
  (:require [photochem.store.codec :as codec])
  (:import (java.time Duration Instant)))

(defn- hours-before ^String [^Instant now hours]
  (codec/instant-str (.minus now (Duration/ofMinutes (long (* 60 hours))))))

(defn- since?
  "Whether time t is within the `hours` before now."
  [t now hours]
  (boolean (and t (pos? (compare t (hours-before now hours))))))

(defn inventory-open?
  "Whether an inventory was started and hasn't finished."
  [{:keys [inventory_started_at inventory_finished_at]}]
  (boolean (and inventory_started_at
                (or (nil? inventory_finished_at)
                    (neg? (compare inventory_finished_at inventory_started_at))))))

(defn due
  "What a wake-up should do for a source, given its saved state: nil, {:pass :changes},
   {:pass :inventory} or {:pass :inventory :resume? true}.
   Once the region is backfilled a due changes pass goes first, so a box that keeps failing
   can't hold up the changes. An open inventory is resumed until the next one is due, then
   started again."
  [state now {:keys [inventory-every-hours changes-every-hours blocked-wait-hours changes?]}]
  (cond
    (since? (:blocked_at state) now blocked-wait-hours)
    nil

    (and changes? (:backfilled_at state) (not (since? (:synced_at state) now changes-every-hours)))
    {:pass :changes}

    (and (inventory-open? state) (since? (:inventory_started_at state) now inventory-every-hours))
    {:pass :inventory :resume? true}

    (not (since? (:inventory_started_at state) now inventory-every-hours))
    {:pass :inventory}))

(defn quiet-boxes
  "The searched boxes (units that aren't split) with no successful inventory since `since`:
   their homes are close to being marked stale without anyone looking."
  [units since]
  (->> units
       (remove :split)
       (remove #(and (:done_at %) (pos? (compare (:done_at %) since))))
       (sort-by :path)))

;; ------------------------------------------------------------------ comparing listings

(defn newest-per-home
  "Sources list some homes twice. Keeps the entry with the newest version for each source id,
   in the order the entries came."
  [entries]
  (let [newest (reduce (fn [m {:keys [source-id version] :as e}]
                         (let [kept (get m source-id)]
                           (if (and kept (neg? (compare (str version) (str (:version kept)))))
                             m
                             (assoc m source-id e))))
                       {} entries)]
    (into [] (comp (filter #(identical? % (newest (:source-id %)))) (distinct)) entries)))

(defn- same-number? [a b]
  (if (and (number? a) (number? b)) (== a b) (= a b)))

(defn changed?
  "Whether an inventory entry differs from the listing stored from it (its :raw)."
  [entry raw]
  (not (and (= (:version entry) (:version raw))
            (= (:status entry) (:status raw))
            (same-number? (:price entry) (:price raw)))))

(defn diff
  "Splits entries by what's stored (source id -> stored source listing):
   {:fetch [entry] :same [[entry stored]]}. Unknown and changed entries need their details."
  [entries stored]
  (reduce (fn [acc e]
            (let [s (get stored (:source-id e))]
              (if (or (nil? s) (changed? e (:raw s)))
                (update acc :fetch conj e)
                (update acc :same conj [e s]))))
          {:fetch [] :same []}
          entries))
