(ns ^:integration photochem.crawl-runner-test
  "The crawler against a fake source, on the local AWS emulator."
  (:refer-clojure :exclude [run!])
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.crawl.region :as region]
            [photochem.crawl.runner :as runner]
            [photochem.sources.protocol :as p]
            [photochem.store :as store]
            [photochem.store.crawls :as crawls]
            [photochem.test-util :as tu])
  (:import (java.time Duration Instant)))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(def parker (region/region "parker"))

(def settings
  {:inventory-every-hours 24 :changes-every-hours 3 :blocked-wait-hours 6 :changes-overlap-minutes 60
   :stale-days 3 :max-photos 20 :parallel-upserts 8 :max-depth 6
   :sources {"fake" {:box-limit 15 :changes? true}
             "other" {:box-limit 15}}})

(defn- home
  "A home for sale in Parker, spread on a grid about 1 km apart."
  [i]
  (let [[lng lat] (:center parker)]
    {:source "fake" :source-id (str "h" i) :version "2026-12-01T00:00:00Z" :url nil :status "active"
     :price (+ 400000 i) :beds 3 :baths 2 :sqft 2000 :property-type "single_family"
     :address {:line (str (inc i) " Fake St") :city "Parker" :state "CO" :zip "80134"}
     :location [(+ lng (* 0.012 (- (mod i 8) 3.5))) (+ lat (* 0.012 (- (quot i 8) 2)))]
     :mls {:name "FAKE" :id (str i)}
     :photos [{:url (str "https://img.example/" i "-a.jpg") :position 0 :source-labels ["kitchen"]}
              {:url (str "https://img.example/" i "-b.jpg") :position 1 :source-labels ["bedroom"]}]}))

(defn- in-box? [[w s e n] [lng lat]] (and (<= w lng) (< lng e) (<= s lat) (< lat n)))

(defn- fake-source
  "A source over the homes in atom `homes`, 10 per page, newest version first.
   opts: :tick (called on every page), :fail (fn [box] -> exception to throw or nil),
   :dups (source ids also listed once more with an older version)."
  [homes calls & [{:keys [tick fail dups]}]]
  (reify p/Source
    (source-name [_] "fake")
    (inventory-page [_ box cursor]
      (swap! calls update :pages (fnil inc 0))
      (when tick (tick))
      (when-let [e (and fail (fail box))] (throw e))
      (let [entries (->> (vals @homes)
                         (filter #(in-box? box (:location %)))
                         (mapcat (fn [l] (let [e (select-keys l [:source-id :version :price :status :location])]
                                           (if (contains? dups (:source-id l)) [e (assoc e :version "2000-01-01T00:00:00Z")] [e]))))
                         (sort-by :version #(compare %2 %1)))
            offset (or cursor 0)]
        {:total (count entries)
         :entries (vec (take 10 (drop offset entries)))
         :next (when (< (+ offset 10) (count entries)) (+ offset 10))}))
    (changes-page [this box cursor] (p/inventory-page this box cursor))
    (listings [_ entries]
      (swap! calls update :listings (fnil + 0) (count entries))
      (vec (keep #(get @homes (:source-id %)) entries)))
    (photo-url [_ url _] url)))

(def t0 (Instant/parse "2026-12-18T12:00:00Z"))

(defn- world [n]
  {:homes (atom (into {} (map (fn [i] [(str "h" i) (home i)])) (range n)))
   :calls (atom {})
   :clock (atom t0)})

(defn- later! [{:keys [clock]} hours] (swap! clock #(.plus ^Instant % (Duration/ofMinutes (long (* 60 hours))))))

(defn- run! [{:keys [homes calls clock]} & [{:keys [pass minutes source-opts]}]]
  (reset! calls {})
  (runner/run! {:store (tu/store) :source (fake-source homes calls source-opts) :region parker :settings settings
                :clock #(deref clock) :deadline (.plus ^Instant @clock (Duration/ofMinutes (or minutes 10))) :pass pass}))

(defn- property [source-id]
  (let [{:keys [property_id]} (get (store/source-listings (tu/store) "fake" [source-id]) source-id)]
    (store/property-by-id (tu/store) property_id)))

(defn- stored-count [n] (count (store/source-listings (tu/store) "fake" (map #(str "h" %) (range n)))))

(deftest backfill-splits-boxes-and-stores-every-home
  (let [w (world 40)
        r (run! w)]
    (is (= ["inventory" "done"] [(:pass r) (:outcome r)]))
    (is (= 40 (stored-count 40)))
    (is (= {:created 40 :fetched 40 :entries 40 :new-photos 80 :boxes 4} (select-keys (:counts r) [:created :fetched :entries :new-photos :boxes])))
    (is (= 40 (:listings @(:calls w))) "each home's details fetched once")
    (testing "the split is remembered"
      (let [units (crawls/units (tu/store) "parker" "fake")]
        (is (:split (units "")))
        (is (= 40 (reduce + (keep :listings (vals units)))))))
    (testing "the region is backfilled"
      (let [state (crawls/state (tu/store) "parker" "fake")]
        (is (some? (:backfilled_at state)))
        (is (= (:inventory_started_at state) (:synced_at state) (:inventory_complete_from state)))))
    (testing "the run is recorded"
      (is (= r (dissoc (crawls/run-by-id (tu/store) (:id r)) :PK :SK :GSI1PK :GSI1SK))))))

(deftest a-second-inventory-fetches-nothing
  (let [w (world 40)]
    (run! w {:source-opts {:dups #{"h1" "h2"}}})
    (later! w 1)
    (is (= :nothing-due (:outcome (run! w))) "within a day and three hours")
    (let [r (run! w {:pass :inventory :source-opts {:dups #{"h1" "h2"}}})]
      (is (= "done" (:outcome r)))
      (is (nil? (:listings @(:calls w))) "no details requested, duplicates included")
      (is (= {:touched 40 :entries 40} (select-keys (:counts r) [:touched :entries :fetched :created :updated])))
      (is (= "2026-12-18T13:00:00.000000Z" (:last_seen (property "h7")))))))

(deftest changed-listings-are-fetched-again
  (let [w (world 40)]
    (run! w)
    (later! w 1)
    (swap! (:homes w) #(-> % (assoc-in ["h1" :price] 390000) (assoc-in ["h2" :status] "pending")
                           (assoc-in ["h3" :version] "2026-12-18T12:30:00Z")))
    (let [r (run! w {:pass :inventory})]
      (is (= 3 (:listings @(:calls w))))
      (is (= {:fetched 3 :updated 3 :touched 37} (select-keys (:counts r) [:fetched :updated :touched :created])))
      (is (= 390000 (:price (property "h1"))))
      (is (= "pending" (:status (property "h2")))))))

(deftest changes-pass-pages-back-to-the-last-sync
  (let [w (world 40)]
    (run! w)
    (later! w 4)
    (swap! (:homes w) #(-> % (assoc-in ["h5" :version] "2026-12-18T15:00:00Z") (assoc-in ["h5" :price] 380000)
                           (assoc "h41" (assoc (home 41) :version "2026-12-18T15:30:00Z"))))
    (let [r (run! w)]
      (is (= ["changes" "done"] [(:pass r) (:outcome r)]))
      (is (= 1 (:pages @(:calls w))) "the first page reaches homes older than the last sync")
      (is (= {:fetched 2 :created 1 :updated 1} (select-keys (:counts r) [:fetched :created :updated])))
      (is (= 380000 (:price (property "h5"))))
      (is (= "2026-12-18T16:00:00.000000Z" (:synced_at (crawls/state (tu/store) "parker" "fake"))))
      (is (= :nothing-due (:outcome (run! w)))))))

(deftest an-inventory-out-of-time-resumes-where-it-stopped
  (let [w (world 40)
        tick #(later! w (/ 1 60))
        first-run (run! w {:minutes 3 :source-opts {:tick tick}})
        first-calls @(:calls w)]
    (is (= "unfinished" (:outcome first-run)))
    (is (< 0 (:boxes (:counts first-run)) 4))
    (let [second-run (run! w {:source-opts {:tick tick}})]
      (is (= ["inventory" "done" true] ((juxt :pass :outcome :resumed) second-run)))
      (is (= 40 (+ (:listings first-calls) (:listings @(:calls w)))) "no home fetched twice")
      (is (= 4 (+ (:boxes (:counts first-run)) (:boxes (:counts second-run)))))
      (is (= 40 (stored-count 40))))))

(deftest a-failed-box-is-retried-on-the-next-wake-up
  (let [w (world 40)
        failing (atom true)
        fail (fn [box] (when (and @failing (= box (region/box-at (:bbox parker) "0"))) (ex-info "boom" {})))
        r (run! w {:source-opts {:fail fail}})]
    (is (= "unfinished" (:outcome r)))
    (is (= "boom" (:error ((crawls/units (tu/store) "parker" "fake") "0"))))
    (is (nil? (:backfilled_at (crawls/state (tu/store) "parker" "fake"))))
    (reset! failing false)
    (let [r2 (run! w {:source-opts {:fail fail}})]
      (is (= ["done" 1] [(:outcome r2) (:boxes (:counts r2))]))
      (is (nil? (:error ((crawls/units (tu/store) "parker" "fake") "0"))))
      (is (= 40 (stored-count 40))))))

(deftest unseen-homes-leave-the-market-and-come-back
  (let [w (world 40)]
    (run! w)
    ;; a home only another source lists, and that source hasn't completed an inventory
    (store/upsert-listing! (tu/store) (assoc (home 50) :source "other" :source-id "o1" :mls {:name "OTHER" :id "1"})
                           {:now t0})
    (swap! (:homes w) dissoc "h1" "h2" "h3")
    (later! w (* 24 4))
    (let [r (run! w {:pass :inventory})]
      (is (= 3 (:marked-off-market (:counts r))))
      (is (= ["off_market" "off_market" "off_market" "active"] (map (comp :status property) ["h1" "h2" "h3" "h4"])))
      (is (= "active" (:status (store/property-by-id (tu/store) (:property_id (get (store/source-listings (tu/store) "other" ["o1"]) "o1")))))
          "no source of it vouches that it's gone"))
    (testing "a home listed again comes back"
      (swap! (:homes w) assoc "h2" (home 2))
      (later! w 1)
      (let [r (run! w {:pass :inventory})]
        (is (= {:back-on-market 1 :fetched 1 :updated 1} (select-keys (:counts r) [:back-on-market :fetched :updated])))
        (is (= "active" (:status (property "h2"))))))))

(deftest one-crawl-of-a-source-at-a-time
  (let [w (world 3)]
    (is (crawls/acquire-lease! (tu/store) "fake" "someone" t0 (.plus t0 (Duration/ofMinutes 20))))
    (is (= :lease-held (:outcome (run! w))))
    (is (nil? (:pages @(:calls w))))
    (testing "an expired lease is taken"
      (later! w 1)
      (is (= "done" (:outcome (run! w)))))))

(deftest a-blocked-source-waits
  (let [w (world 40)
        r (run! w {:source-opts {:fail (constantly (ex-info "403" {:status 403 :blocked? true}))}})]
    (is (= "blocked" (:outcome r)))
    (is (some? (:blocked_at (crawls/state (tu/store) "parker" "fake"))))
    (later! w 5)
    (is (= :nothing-due (:outcome (run! w))))
    (later! w 2)
    (is (= "done" (:outcome (run! w))) "it resumes the inventory after 6 hours")))
