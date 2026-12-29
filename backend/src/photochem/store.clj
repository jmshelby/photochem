(ns photochem.store
  "Everything photochem keeps in DynamoDB, by what callers want to do with it.
   Key layouts are in photochem.store.keys."
  (:require [clojure.tools.logging :as log]
            [photochem.classify.taxonomy :as tax]
            [photochem.merge :as merge]
            [photochem.store.client :as client]
            [photochem.store.codec :as codec]
            [photochem.store.geo :as geo]
            [photochem.store.keys :as k]
            [photochem.util :as u]))

(defn- timestamp [& [instant]] (codec/instant-str (or instant (u/now))))

;; ------------------------------------------------------------------ settings

(defn get-setting [store setting-name] (client/get-item store (k/setting setting-name)))
(defn put-setting! [store setting-name m] (client/put! store (merge m (k/setting setting-name))))
(defn delete-setting! [store setting-name] (client/delete! store (k/setting setting-name)))

(defn visitor-secret!
  "What this stage signs visitor ids with. Made with generate the first time anyone asks, and the
   same for everyone from then on."
  [store generate]
  (let [stored #(:value (get-setting store "visitor-secret"))]
    (or (stored)
        (do (try (client/put! store (assoc (k/setting "visitor-secret") :value (generate)) {:if [:not-exists :PK]})
                 (catch clojure.lang.ExceptionInfo e
                   (when-not (client/conflict? e) (throw e))))
            (stored)))))

;; ------------------------------------------------------------------ properties and photos

(defn property-by-id [store id] (client/get-item store (k/property id)))

(defn property-photos
  "A property's photos in listing order, without the ones its listings dropped unless asked."
  [store property-id & [{:keys [with-removed?]}]]
  (->> (client/query store (k/property-pk property-id) {:prefix k/photo-prefix})
       (remove #(and (:removed_at %) (not with-removed?)))
       (sort-by :position)
       vec))

(defn photo-of [store property-id id] (client/get-item store (k/photo property-id id)))

(defn photo-by-id [store id]
  (when-let [key (first (client/query store (k/photo-id-pk id) {:index "GSI2" :with-keys? true}))]
    (client/get-item store (select-keys key [:PK :SK]))))

;; ------------------------------------------------------------------ discovery pool

(defn- in-pool? [{:keys [center radius_km price_min price_max beds_min baths_min sqft_min sqft_max property_types]}
                 min-categories
                 {:keys [location price beds baths sqft property_type comparable_categories]}]
  (let [within? (fn [x lo hi]
                  (or (and (nil? lo) (nil? hi))
                      (and x (or (nil? lo) (<= lo x)) (or (nil? hi) (<= x hi)))))]
    (and (<= min-categories (count comparable_categories))
         (within? price price_min price_max)
         (within? beds beds_min nil)
         (within? baths baths_min nil)
         (within? sqft sqft_min sqft_max)
         (or (empty? property_types) (contains? (set property_types) property_type))
         (<= (geo/distance-m center (:coordinates location)) (* 1000 radius_km)))))

(defn find-pool
  "Active homes inside the filters' circle with at least min-categories comparable rooms.
   Returns only the fields the pool index carries (see table.json)."
  [store {:keys [center radius_km price_min price_max] :as filters} min-categories]
  (let [prices [(k/pool-sk "active" price_min)
                ;; ~ sorts after every id, so homes at exactly price_max are included
                (str (k/pool-sk "active" (or price_max 9999999999)) "#~")]]
    (->> (geo/cells-covering center (* 1000 radius_km) k/pool-precision)
         (pmap #(client/query store (k/pool-pk %) {:index "GSI1" :between prices}))
         (into [] (comp cat (filter #(in-pool? filters min-categories %)))))))

;; ------------------------------------------------------------------ comparable rooms

(defn- rollup
  "The rooms a home can be compared in, going by its photos' tags."
  [photos]
  (vec (sort (set (keep (comp tax/comparable-category :source_labels) photos)))))

(defn refresh-comparable!
  "Recomputes comparable_categories of a stored home. Returns :updated, :same, or :gone when
   there's no such home."
  [store id]
  (let [{:keys [rev comparable_categories] :as p} (property-by-id store id)
        rooms (when p (rollup (property-photos store id)))]
    (cond
      (nil? p) :gone
      (= rooms comparable_categories) :same
      :else (try (client/update! store (k/property id) {:set {:comparable_categories rooms} :if [:= :rev rev]})
                 :updated
                 (catch clojure.lang.ExceptionInfo e
                   ;; a crawl stored the home meanwhile, and that recomputes it too
                   (if (client/conflict? e) :same (throw e)))))))

;; ------------------------------------------------------------------ upserting listings

(def max-photos-per-listing
  "A transaction holds at most 100 writes. A new photo is two, and a listing that swaps all its
   photos also removes as many as it adds."
  30)

(defn- listing-guards
  "The keys that identify a listing's home, strongest first."
  [listing]
  (cond-> []
    (merge/mls-key listing) (conj (k/mls-guard (merge/mls-key listing)))
    (merge/normalize-address (:address listing)) (conj (k/address-guard (merge/normalize-address (:address listing))))))

(defn- guard-owner [store guard] (:owner (client/get-item store guard)))

(defn- near-match [store {:keys [location] :as listing}]
  (when location
    (->> (geo/cells-covering location merge/match-distance-m k/near-precision)
         (mapcat #(client/query store (k/near-pk %) {:index "GSI4"}))
         (map (fn [p] (assoc p :distance (geo/distance-m location (get-in p [:location :coordinates])))))
         (filter #(<= (:distance %) merge/match-distance-m))
         (sort-by :distance)
         (filter #(merge/same-home? listing %))
         first :id)))

(defn- guarded-urls
  "Urls among a listing's photos that a stored photo already owns, except the listing's own."
  [store property-id {:keys [source source-id photos]} existing]
  (let [own (set (keep #(when (and (= source (:source %)) (= source-id (:source_id %))) (:source_url %)) existing))
        unknown (into [] (comp (map :url) (remove own) (distinct)) photos)
        guards (into {} (map (juxt :PK identity)) (client/get-items store (map k/url-guard unknown)))]
    (set (for [url unknown
               :let [g (guards (:PK (k/url-guard url)))]
               :when g]
           (do (when (not= property-id (:owner g))
                 (log/warn "Photo already belongs to another property, skipped"
                           {:url url :owner (:owner g) :property property-id}))
               url)))))

(defn- photo-writes
  "Transaction writes for a listing's photos (see merge/photo-changes): new ones are created,
   known ones updated only when something changed, dropped ones marked removed_at and taken off
   the work queue. Returns {:writes [..] :new-ids [..] :removed-ids [..]
   :comparable [..]}, the last being the home's comparable categories afterwards."
  [store property-id {:keys [source source-id] :as listing} {:keys [existing max-photos now run-tag]}]
  (let [{:keys [update restore remove add] :as changes}
        (merge/photo-changes existing listing {:max-photos max-photos
                                               :guarded (guarded-urls store property-id listing existing)})
        key-of #(k/photo property-id (:id %))]
    {:writes (concat
              (for [[known fields] update]
                {:update (key-of known) :set (assoc fields :updated_at now)})
              (for [[known fields] restore]
                {:update (key-of known)
                 :set (merge fields {:updated_at now}
                             (k/photo-index (assoc (dissoc known :removed_at) :updated_at now)))
                 :remove [:removed_at]})
              (for [known remove]
                {:update (key-of known) :set {:removed_at now :updated_at now} :remove [:GSI3PK :GSI3SK]})
              (mapcat (fn [{:keys [url position title source-labels]}]
                        (let [id (u/short-id "photo" url)
                              photo {:id id :property_id property-id :source source :source_id source-id :source_url url
                                     :position position :source_labels source-labels :title title
                                     :status "pending_download" :created_at now :updated_at now :run_tag run-tag}]
                          [{:put (merge photo (k/photo property-id id) (k/photo-index photo)) :if [:not-exists :PK]}
                           {:put (assoc (k/url-guard url) :owner property-id :photo_id id) :if [:not-exists :PK]}]))
                      add))
     :new-ids (mapv #(u/short-id "photo" (:url %)) add)
     :removed-ids (mapv :id remove)
     :comparable (rollup (merge/photos-after existing changes))}))

(defn- try-upsert! [store {:keys [source source-id url] :as listing} {:keys [run-tag max-photos now]}]
  (let [known (client/get-item store (k/source-listing source source-id))
        guards (mapv (fn [g] (assoc g :owner (guard-owner store g))) (listing-guards listing))
        existing-id (or (:property_id known) (some :owner guards) (near-match store listing))
        existing (when existing-id (property-by-id store existing-id))
        pid (or existing-id (u/short-id "property" source source-id))
        free (filterv (comp nil? :owner) guards)
        _ (doseq [g guards :when (and (:owner g) (not= pid (:owner g)))]
            (log/warn "Key already belongs to another property, left alone" {:key (:PK g) :owner (:owner g) :property pid}))
        sources (into [] (distinct) (conj (vec (:sources existing)) (u/remove-nils {:source source :source_id source-id :url url})))
        photos (photo-writes store pid listing {:existing (when existing (property-photos store pid {:with-removed? true}))
                                                :max-photos max-photos :now now :run-tag run-tag})
        property (u/remove-nils
                  (merge {:id pid :first_seen now :run_tag run-tag}
                         existing
                         (merge/fields-to-set existing listing)
                         {:comparable_categories (:comparable photos)
                          :sources sources :last_seen now :updated_at now
                          :guards (into (vec (:guards existing)) (map :PK) free)
                          :rev (inc (:rev existing 0))}))]
    (client/transact!
     store
     (concat
      [(if existing
         {:update (k/property pid) :set (merge (dissoc property :id) (k/property-index property))
          :if [:= :rev (:rev existing)]}
         {:put (merge property (k/property pid) (k/property-index property)) :if [:not-exists :PK]})
       {:put (merge (k/source-listing source source-id)
                    {:property_id pid :url url :last_seen now :first_seen (:first_seen known now)
                     :run_tag (if known (:run_tag known) run-tag)
                     :raw (dissoc listing :photos :description)})}]
      (for [g free] {:put (assoc g :owner pid) :if [:not-exists :PK]})
      (:writes photos)))
    {:property-id pid :created? (nil? existing) :new-photo-ids (:new-ids photos) :removed-photo-ids (:removed-ids photos)}))

(defn upsert-listing!
  "Stores a NormalizedListing: finds its property by source id, MLS number, address or distance,
   or creates one, and brings its photos up to date. One transaction, retried from the start when
   another writer touches the same home.
   Returns {:property-id id :created? bool :new-photo-ids [..] :removed-photo-ids [..]}."
  [store listing & [{:keys [max-photos now run-tag] :or {max-photos 20}}]]
  (when (> max-photos max-photos-per-listing)
    (throw (ex-info (str "At most " max-photos-per-listing " photos per listing") {:max-photos max-photos})))
  (let [opts {:max-photos max-photos :now (timestamp now) :run-tag run-tag}]
    (loop [attempt 1]
      (let [r (try (try-upsert! store listing opts)
                   (catch clojure.lang.ExceptionInfo e
                     (cond (not (client/conflict? e)) (throw e)
                           (< attempt 10) ::retry
                           :else (throw (ex-info "Gave up on a listing that kept changing"
                                                 (assoc (select-keys listing [:source :source-id]) :attempts attempt) e)))))]
        (if (= ::retry r)
          (do (Thread/sleep (long (rand-int (* 20 attempt))))
              (recur (inc attempt)))
          r)))))

;; ------------------------------------------------------------------ what the crawler compares

(defn source-listings
  "The stored listings of one source, by source id. Each holds :property_id and :raw, the
   NormalizedListing (without photos and description) it was last stored from."
  [store source source-ids]
  (into {}
        (map (fn [item] [(get-in item [:raw :source-id]) (dissoc item :PK :SK)]))
        (client/get-items store (map #(k/source-listing source %) source-ids))))

(defn touch-property!
  "A source still lists the home and nothing changed: only last_seen moves. Returns the property,
   or nil when there's none."
  [store id & [now]]
  (try (client/update! store (k/property id) {:set {:last_seen (timestamp now)} :if [:exists :PK]})
       (catch clojure.lang.ExceptionInfo e
         (if (client/conflict? e) nil (throw e)))))

(def for-sale
  "Statuses of homes that are on the market."
  ["active" "pending" "contingent"])

(defn homes-for-sale
  "Homes for sale inside the circle, with only the fields the pool index carries."
  [store center radius-m]
  (->> (geo/cells-covering center radius-m k/pool-precision)
       (pmap (fn [cell] (into [] (mapcat #(client/query store (k/pool-pk cell) {:index "GSI1" :prefix (str % "#")})) for-sale)))
       (into [] (comp cat (filter #(<= (geo/distance-m center (get-in % [:location :coordinates])) radius-m))))))

(defn stale-properties
  "The homes-for-sale nobody has seen since cutoff (a timestamp string)."
  [store center radius-m cutoff]
  (filterv #(neg? (compare (:last_seen %) cutoff)) (homes-for-sale store center radius-m)))

(defn mark-off-market!
  "Takes a home off the market, unless it was seen after cutoff, is already off it, or (:when
   property) says no. A home seen while this runs stays. Returns whether it was marked."
  [store id cutoff & [{pred :when :or {pred (constantly true)}}]]
  (let [p (property-by-id store id)]
    (if (and p (not= "off_market" (:status p)) (neg? (compare (:last_seen p) cutoff)) (pred p))
      (let [p' (assoc p :status "off_market")]
        (try (client/update! store (k/property id)
                             {:set (merge {:status "off_market" :updated_at (timestamp) :rev (inc (:rev p 0))}
                                          (select-keys (k/property-index p') [:GSI1SK]))
                              :if [:and [:= :rev (:rev p)] [:= :last_seen (:last_seen p)]]})
             true
             (catch clojure.lang.ExceptionInfo e
               (if (client/conflict? e) false (throw e)))))
      false)))

;; ------------------------------------------------------------------ sessions

(defn create-session!
  "m needs :visitor_id. Returns the stored session."
  [store m]
  (let [now (timestamp)
        s (merge {:id (u/uuid) :comparisons 0 :skips 0 :shown_photos [] :created_at now :updated_at now} m)
        key (k/session (:visitor_id s) (:id s))]
    (client/put! store (merge s key) {:if [:not-exists :PK]})
    (client/get-item store key)))

(defn get-session
  "Nil when it doesn't exist, was deleted, or belongs to another visitor."
  [store visitor-id id]
  (let [s (client/get-item store (k/session visitor-id id))]
    (when-not (:deleted s) s)))

(defn list-sessions [store visitor-id]
  (->> (client/query store (k/visitor-pk visitor-id) {:prefix k/session-prefix})
       (remove :deleted)
       (sort-by :updated_at #(compare %2 %1))
       vec))

(defn update-session! [store {:keys [visitor_id id]} changes]
  (client/update! store (k/session visitor_id id)
                  {:set (assoc changes :updated_at (timestamp)) :if [:exists :PK]}))

;; ------------------------------------------------------------------ comparisons

(defn- comparison-by-id [store session-id id]
  (when id (client/get-item store (k/comparison session-id id))))

(defn pending-comparison
  "The comparison a session is waiting on, if any."
  [store {:keys [id pending_comparison_id]}]
  (comparison-by-id store id pending_comparison_id))

(defn queued-comparison
  "The comparison that will be pending once the pending one is answered, if any."
  [store {:keys [id queued_comparison_id]}]
  (comparison-by-id store id queued_comparison_id))

(defn- put-comparison!
  "Stores pair as a new comparison, under attribute k of its session if condition holds."
  [store {:keys [visitor_id] sid :id} {:keys [left right] :as pair} k condition]
  (let [now (timestamp)
        c (assoc pair :id (u/time-id) :session_id sid :token (u/uuid) :shown_at now)]
    (client/transact!
     store
     [{:update (k/session visitor_id sid)
       :set {k (:id c) :updated_at now}
       :append {:shown_photos [(:photo_id left) (:photo_id right)]}
       :if [:and [:exists :PK] [:not-exists k] condition]}
      {:put (merge c (k/comparison sid (:id c))) :if [:not-exists :PK]}
      {:put (assoc (k/token-guard (:token c)) :session_id sid :comparison_id (:id c)) :if [:not-exists :PK]}])
    c))

(defn add-comparison!
  "Shows a session its next pair, {:key k :left side :right side} with a side being
   {:property_id :photo_id}. If another request already added one, returns that one instead."
  [store {:keys [visitor_id id] :as session} pair]
  (try
    (put-comparison! store session pair :pending_comparison_id [:not-exists :queued_comparison_id])
    (catch clojure.lang.ExceptionInfo e
      (or (when (client/conflict? e)
            (pending-comparison store (get-session store visitor_id id)))
          (throw e)))))

(defn queue-comparison!
  "Prepares the pair after the pending one, so its photos can load early. If another request
   already did, returns that one instead; nil when the session has moved on."
  [store {:keys [visitor_id id pending_comparison_id] :as session} pair]
  (try
    (put-comparison! store session pair :queued_comparison_id [:= :pending_comparison_id pending_comparison_id])
    (catch clojure.lang.ExceptionInfo e
      (when-not (client/conflict? e) (throw e))
      (let [s (get-session store visitor_id id)]
        (when (= pending_comparison_id (:pending_comparison_id s))
          (queued-comparison store s))))))

(defn record-choice!
  "Answers the pending comparison (left, right or skip) and applies changes to the session, such
   as its new :ratings. The queued comparison, if any, becomes the pending one. Returns :recorded,
   :duplicate when it was already answered, or :not-found."
  [store {:keys [visitor_id] sid :id :as session} comparison-id choice changes]
  (loop [{queued :queued_comparison_id} session
         tries 0]
    (let [now (timestamp)
          result
          (try
            (client/transact!
             store
             [{:update (k/comparison sid comparison-id)
               :set {:choice choice :answered_at now}}
              ;; only an unanswered comparison is ever pending, so this one check covers both writes
              {:update (k/session visitor_id sid)
               :set (cond-> (assoc changes :updated_at now) queued (assoc :pending_comparison_id queued))
               :remove (if queued [:queued_comparison_id] [:pending_comparison_id])
               :add (if (= "skip" choice) {:skips 1} {:comparisons 1})
               :if [:and [:= :pending_comparison_id comparison-id]
                    (if queued [:= :queued_comparison_id queued] [:not-exists :queued_comparison_id])]}])
            :recorded
            (catch clojure.lang.ExceptionInfo e
              (when-not (client/conflict? e) (throw e))
              (let [c (comparison-by-id store sid comparison-id)
                    s (get-session store visitor_id sid)]
                (cond (:choice c) :duplicate
                      (or (nil? c) (not= comparison-id (:pending_comparison_id s))) :not-found
                      ;; one was queued since the session was read
                      (< tries 5) s
                      :else (throw e)))))]
      (if (map? result) (recur result (inc tries)) result))))

(defn session-comparisons
  "Every comparison of a session, in the order shown."
  [store session-id]
  (client/query store (k/comparison-pk session-id) {:prefix k/comparison-prefix}))

(defn comparison-by-token
  "The comparison behind an opaque image URL."
  [store token]
  (when-let [{:keys [session_id comparison_id]} (client/get-item store (k/token-guard token))]
    (comparison-by-id store session_id comparison_id)))
