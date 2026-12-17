(ns photochem.store
  "Everything photochem keeps in DynamoDB, by what callers want to do with it.
   Key layouts are in photochem.store.keys."
  (:require [clojure.tools.logging :as log]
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

;; ------------------------------------------------------------------ properties and photos

(defn property-by-id [store id] (client/get-item store (k/property id)))

(defn property-photos
  "A property's photos in listing order."
  [store property-id]
  (->> (client/query store (k/property-pk property-id) {:prefix k/photo-prefix})
       (sort-by :position)
       vec))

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

;; ------------------------------------------------------------------ upserting listings

(def max-photos-per-listing
  "Each photo is two writes in a transaction that holds at most 100."
  45)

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

(defn- photo-writes
  "Transaction writes for a listing's photos: new ones are created, known ones only updated when
   something changed. Returns {:writes [..] :new-ids [..]}."
  [store property-id {:keys [source photos]} {:keys [existing max-photos now run-tag]}]
  (let [by-id (into {} (map (juxt :id identity)) existing)
        ;; photos from other sources count toward the cap (they are mostly the same MLS photos)
        cap (max 0 (- max-photos (count (remove #(= source (:source %)) existing))))
        chosen (if (zero? cap) [] (merge/select-photos (into [] (u/distinct-by :url photos)) cap))]
    (reduce
     (fn [acc {:keys [url position title source-labels]}]
       (let [id (u/short-id "photo" url)
             known (get by-id id)
             fields {:position position :source_labels source-labels :title title}]
         (cond
           known
           (cond-> acc
             (not= (u/remove-nils fields) (u/remove-nils (select-keys known (keys fields))))
             (update :writes conj {:update (k/photo property-id id) :set (assoc fields :updated_at now)}))

           (guard-owner store (k/url-guard url))
           (do (log/warn "Photo already belongs to another property, skipped" {:photo id :property property-id}) acc)

           :else
           (let [photo (merge fields {:id id :property_id property-id :source source :source_url url
                                      :status "pending_download" :created_at now :updated_at now :run_tag run-tag})]
             (-> acc
                 (update :writes conj
                         {:put (merge photo (k/photo property-id id) (k/photo-index photo)) :if [:not-exists :PK]}
                         {:put (assoc (k/url-guard url) :owner property-id :photo_id id) :if [:not-exists :PK]})
                 (update :new-ids conj id))))))
     {:writes [] :new-ids []}
     chosen)))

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
        property (u/remove-nils
                  (merge {:id pid :first_seen now :comparable_categories [] :run_tag run-tag}
                         existing
                         (merge/fields-to-set existing listing)
                         {:sources sources :last_seen now :updated_at now
                          :guards (into (vec (:guards existing)) (map :PK) free)
                          :rev (inc (:rev existing 0))}))
        photos (photo-writes store pid listing {:existing (when existing (property-photos store pid))
                                                :max-photos max-photos :now now :run-tag run-tag})]
    (client/transact!
     store
     (concat
      [(if existing
         ;; comparable_categories belongs to the classifier, which may be writing it right now
         {:update (k/property pid) :set (merge (dissoc property :id :comparable_categories) (k/property-index property))
          :if [:= :rev (:rev existing)]}
         {:put (merge property (k/property pid) (k/property-index property)) :if [:not-exists :PK]})
       {:put (merge (k/source-listing source source-id)
                    {:property_id pid :url url :last_seen now :first_seen (:first_seen known now)
                     :run_tag (if known (:run_tag known) run-tag)
                     :raw (dissoc listing :photos :description)})}]
      (for [g free] {:put (assoc g :owner pid) :if [:not-exists :PK]})
      (:writes photos)))
    {:property-id pid :created? (nil? existing) :new-photo-ids (:new-ids photos)}))

(defn upsert-listing!
  "Stores a NormalizedListing: finds its property by source id, MLS number, address or distance,
   or creates one, and adds its new photos. One transaction, retried from the start when another
   writer touches the same home. Returns {:property-id id :created? bool :new-photo-ids [..]}."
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

(defn add-comparison!
  "Shows a session its next pair, {:key k :left side :right side} with a side being
   {:property_id :photo_id}. If another request already added one, returns that one instead."
  [store {:keys [visitor_id] :as session} {:keys [left right] :as pair}]
  (let [now (timestamp)
        sid (:id session)
        c (assoc pair :id (u/time-id) :session_id sid :token (u/uuid) :shown_at now)]
    (try
      (client/transact!
       store
       [{:update (k/session visitor_id sid)
         :set {:pending_comparison_id (:id c) :updated_at now}
         :append {:shown_photos [(:photo_id left) (:photo_id right)]}
         :if [:and [:exists :PK] [:not-exists :pending_comparison_id]]}
        {:put (merge c (k/comparison sid (:id c))) :if [:not-exists :PK]}
        {:put (assoc (k/token-guard (:token c)) :session_id sid :comparison_id (:id c)) :if [:not-exists :PK]}])
      c
      (catch clojure.lang.ExceptionInfo e
        (or (when (client/conflict? e)
              (pending-comparison store (get-session store visitor_id sid)))
            (throw e))))))

(defn record-choice!
  "Answers the pending comparison (left, right or skip) and applies changes to the session, such
   as its new :ratings. Returns :recorded, :duplicate when it was already answered, or :not-found."
  [store {:keys [visitor_id] :as session} comparison-id choice changes]
  (let [now (timestamp)
        sid (:id session)]
    (try
      (client/transact!
       store
       [{:update (k/comparison sid comparison-id)
         :set {:choice choice :answered_at now}}
        ;; only an unanswered comparison is ever pending, so this one check covers both writes
        {:update (k/session visitor_id sid)
         :set (assoc changes :updated_at now)
         :remove [:pending_comparison_id]
         :add (if (= "skip" choice) {:skips 1} {:comparisons 1})
         :if [:= :pending_comparison_id comparison-id]}])
      :recorded
      (catch clojure.lang.ExceptionInfo e
        (if-not (client/conflict? e)
          (throw e)
          (let [c (comparison-by-id store sid comparison-id)]
            (cond (nil? c) :not-found
                  (:choice c) :duplicate
                  :else (throw e))))))))

(defn session-comparisons
  "Every comparison of a session, in the order shown."
  [store session-id]
  (client/query store (k/comparison-pk session-id) {:prefix k/comparison-prefix}))

(defn comparison-by-token
  "The comparison behind an opaque image URL."
  [store token]
  (when-let [{:keys [session_id comparison_id]} (client/get-item store (k/token-guard token))]
    (comparison-by-id store session_id comparison_id)))
