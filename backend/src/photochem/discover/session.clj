(ns photochem.discover.session
  "Discovery sessions: a pool of homes from the visitor's filters, a sequence of blind
   side-by-side room comparisons, and a ranking of their top matches.
   Everything is stored, so a refresh never loses the visitor's place. Nothing here returns
   which home a photo is of until the results."
  (:require [clojure.string :as str]
            [photochem.areas :as areas]
            [photochem.classify.taxonomy :as tax]
            [photochem.discover.pairing :as pairing]
            [photochem.discover.ranking :as ranking]
            [photochem.store :as store]
            [photochem.util :as u])
  (:import (java.security SecureRandom)
           (java.util ArrayList Collections Random)))

(defn http-error [status msg] (ex-info msg {:http/status status :http/message msg}))

;; Not clojure's own rand: SnapStart restores every Lambda from one snapshot, so they would all
;; draw the same numbers. Java reseeds SecureRandom after a restore.
(def ^:private ^SecureRandom secure-random (SecureRandom.))

(defn- sample [n coll]
  (let [xs (ArrayList. ^java.util.Collection (vec coll))]
    (Collections/shuffle xs secure-random)
    (vec (take n xs))))

;; ------------------------------------------------------------------ filters

(def ^:private max-radius-km 100.0)

(defn normalize-filters
  "Accepts either an :area preset id or :center [lng lat] + :radius_km."
  [{:keys [area center radius_km property_types] :as filters}]
  (let [preset (when area (or (areas/area area) (areas/group area)))
        center (or (when (sequential? center) (mapv u/parse-double* center)) (:center preset))
        radius (or (u/parse-double* radius_km) (:radius-km preset))
        [lng lat] center]
    (when-not (and (= 2 (count center)) (number? lng) (number? lat) (<= -180 lng 180) (<= -85 lat 85)
                   (number? radius) (pos? radius))
      (throw (http-error 400 "An area preset or a center and radius are required")))
    (u/remove-nils
     (merge
      (update-vals (select-keys filters [:price_min :price_max :beds_min :baths_min :sqft_min :sqft_max]) u/parse-double*)
      {:area (when preset area)
       :area_name (:name preset)
       :center center
       :radius_km (min max-radius-km (double radius))
       :property_types (when (sequential? property_types) (seq (remove str/blank? (map str property_types))))}))))

(defn preview [store {:keys [discover]} filters]
  (let [pool (store/find-pool store (normalize-filters filters) (:min-categories discover))]
    {:count (count pool)
     :min_pool (:min-pool discover)
     :categories (into (sorted-map) (frequencies (mapcat :comparable_categories pool)))}))

(defn- money [x] (if (>= x 1e6) (format "$%.1fM" (/ x 1e6)) (format "$%dk" (long (/ x 1000)))))

(defn label-for [{:keys [area_name price_min price_max beds_min]}]
  (str/join " · " (remove nil? [(or area_name "Custom area")
                                (cond (and price_min price_max) (str (money price_min) "–" (money price_max))
                                      price_min (str (money price_min) "+")
                                      price_max (str "up to " (money price_max)))
                                (when beds_min (str (long beds_min) "+ bd"))])))

;; ------------------------------------------------------------------ lifecycle

(defn create! [store {:keys [discover]} visitor-id filters]
  (let [{:keys [pool-size min-pool min-categories]} discover
        f (normalize-filters filters)
        pool (sample pool-size (store/find-pool store f min-categories))]
    (when (< (count pool) min-pool)
      (throw (http-error 422 (str "Only " (count pool) " homes match these filters yet — widen the search"))))
    (store/create-session! store {:visitor_id visitor-id :label (label-for f) :filters f
                                  :pool (mapv :id pool)
                                  :categories (into {} (map (juxt :id :comparable_categories)) pool)
                                  :ratings {} :recent []
                                  :status "in_progress"
                                  :seed (.nextInt secure-random Integer/MAX_VALUE)})))

(defn get-session
  "Only the visitor's own: anyone else's is a 404."
  [store visitor-id id]
  (or (store/get-session store visitor-id id)
      (throw (http-error 404 "Session not found"))))

(defn- pairing-state [cfg {:keys [ratings categories recent]}]
  {:ratings (update-keys ratings name)
   :categories (into {} (map (fn [[id rooms]] [(name id) (set rooms)])) categories)
   :recent recent
   :target (get-in cfg [:discover :target-comparisons-per-house])})

(defn progress [cfg s] (pairing/progress (pairing-state cfg s)))

(defn- done? [cfg s]
  (pairing/done? (pairing-state cfg s) (:comparisons s) (get-in cfg [:discover :max-comparisons])))

;; ------------------------------------------------------------------ comparisons

(defn- pick-photo
  "The id of one of a home's photos of a room, preferring ones this session hasn't shown."
  [^Random rng photos room shown]
  (let [ids (keep #(when (= room (tax/comparable-category (:source_labels %))) (:id %)) photos)
        pool (vec (or (seq (remove shown ids)) ids))]
    (when (seq pool) (nth pool (.nextInt rng (count pool))))))

(defn- choose-photos
  "A pair to show in session state s, with a photo each, or nil when no valid pair remains."
  [store cfg s]
  (let [rng (Random. (+ (:seed s) (:comparisons s) (:skips s)))
        shown (set (:shown_photos s))
        state (pairing-state cfg s)]
    (loop [tries 0]
      (when (< tries 6)
        (when-let [{:keys [a b key]} (pairing/choose-pair rng state)]
          (let [[photos-a photos-b] (pmap #(store/property-photos store %) [a b])
                pa (pick-photo rng photos-a key shown)
                pb (pick-photo rng photos-b key shown)]
            (if (and pa pb)
              {:key key :left {:property_id a :photo_id pa} :right {:property_id b :photo_id pb}}
              (recur (inc tries)))))))))

(defn- public-comparison [cfg s {:keys [id key token]}]
  {:comparison_id id
   :category key
   :category_label (str/lower-case (tax/category-labels key key))
   :left {:img (str "/img/" token "/left")}
   :right {:img (str "/img/" token "/right")}
   :progress (progress cfg s)})

(defn- changes-for [s {:keys [left right key]} choice]
  (let [a (:property_id left)
        b (:property_id right)
        ratings (update-keys (:ratings s) name)]
    {:ratings (case choice
                "left" (ranking/update-pair ratings a b)
                "right" (ranking/update-pair ratings b a)
                "skip" ratings)
     :recent (vec (take-last 20 (conj (vec (:recent s)) {:a a :b b :key key})))}))

(defn- after-choice [s comparison choice]
  (-> (merge s (changes-for s comparison choice))
      (update (if (= "skip" choice) :skips :comparisons) inc)))

(defn- upcoming!
  "The comparison to show after pending, chosen before its answer is known: the answer changes the
   ratings a little, and waiting for it would mean waiting for photos after every choice. Nil when
   the answer could be the last one needed."
  [store cfg s pending]
  (or (store/queued-comparison store s)
      (when-not (some #(done? cfg (after-choice s pending %)) ["left" "right"])
        (when-let [pair (choose-photos store cfg (after-choice s pending "skip"))]
          (store/queue-comparison! store s pair)))))

(defn- with-pending
  "Session s as it is with comparison c shown."
  [s {:keys [id left right]}]
  (-> s
      (assoc :pending_comparison_id id)
      (update :shown_photos into [(:photo_id left) (:photo_id right)])))

(defn next-comparison!
  "The comparison waiting for an answer, if there is one, so a refresh shows the same photos.
   Otherwise the next one. With the one after it as :upcoming, so the UI can load its photos early.
   {:done true} once the ranking has settled or no valid pair remains."
  [store cfg visitor-id session-id]
  (let [s (get-session store visitor-id session-id)
        pending (store/pending-comparison store s)
        show (fn [s c]
               (let [upcoming (upcoming! store cfg s c)]
                 (cond-> (public-comparison cfg s c)
                   upcoming (assoc :upcoming (public-comparison cfg s upcoming)))))]
    (cond
      pending (show s pending)
      (or (= "finished" (:status s)) (done? cfg s)) {:done true :progress 1.0}
      :else (if-let [pair (choose-photos store cfg s)]
              (let [c (store/add-comparison! store s pair)]
                (show (with-pending s c) c))
              {:done true :progress (progress cfg s)}))))

(defn answer!
  "Records a choice (left, right or skip). Answering twice changes nothing."
  [store cfg visitor-id session-id comparison-id choice]
  (when-not (#{"left" "right" "skip"} choice)
    (throw (http-error 400 "choice must be left, right or skip")))
  (let [s (get-session store visitor-id session-id)
        pending (store/pending-comparison store s)
        changes (when (= comparison-id (:id pending)) (changes-for s pending choice))]
    (case (store/record-choice! store s comparison-id choice (or changes {}))
      :not-found (throw (http-error 404 "Comparison not found"))
      :duplicate {:ok true :duplicate true :progress (progress cfg s)}
      :recorded (let [s' (after-choice s pending choice)]
                  {:ok true :progress (progress cfg s') :comparisons (:comparisons s') :done (done? cfg s')}))))

(defn comparison-photo
  "The photo behind an opaque comparison image URL, or nil."
  [store token side]
  (when-let [{:keys [property_id photo_id]} (get (store/comparison-by-token store token) (keyword side))]
    (store/photo-of store property_id photo_id)))

;; ------------------------------------------------------------------ results

(defn- exterior-photo
  "The front of the home, or else its first photo."
  [photos]
  (or (first (filter #(= "exterior_front" (:category (tax/tag-category (:source_labels %)))) photos))
      (first photos)))

(defn- photo-path [id] (when id (str "/img/photo/" id)))

(defn compute-ranking
  "Bradley-Terry over all answered comparisons, plus the rooms each home won."
  [comparisons]
  (let [results (for [{:keys [choice key left right]} comparisons
                      :when (#{"left" "right"} choice)
                      :let [[w l] (if (= "left" choice) [left right] [right left])]]
                  {:w (:property_id w) :l (:property_id l) :cat key})
        compared (distinct (mapcat (juxt :w :l) results))
        strengths (ranking/bradley-terry compared (map (juxt :w :l) results))
        scores (ranking/scores-0-100 strengths)
        wins (group-by :w results)
        losses (group-by :l results)]
    (->> compared
         (sort-by (comp - strengths))
         (map-indexed
          (fn [i id]
            {:property_id id :rank (inc i) :score (get scores id)
             :wins (count (wins id)) :losses (count (losses id))
             :loved (->> (wins id) (map :cat) frequencies (sort-by (comp - val)) (map key) (take 3) vec)}))
         vec)))

(def ^:private shown-matches 10)

(defn- with-photo [store {:keys [property_id] :as match}]
  (assoc match :photo_id (:id (exterior-photo (store/property-photos store property_id)))))

(defn- ranked
  "The session's matches, the ones shown with the photo that reveals them."
  [store s]
  (let [[top others] (split-at shown-matches (compute-ranking (store/session-comparisons store (:id s))))]
    (into (vec (pmap #(with-photo store %) top)) others)))

(defn- property-card [store {:keys [property_id photo_id loved] :as match}]
  (let [p (store/property-by-id store property_id)]
    (merge (dissoc match :photo_id)
           (select-keys p [:price :beds :baths :sqft])
           {:address (select-keys (:address p) [:line :city :state :zip])
            :url (:url (first (:sources p)))
            :photo (photo-path photo_id)
            :loved_labels (mapv #(tax/category-labels % %) loved)})))

(defn- present [store cfg s matches]
  {:session_id (:id s) :label (:label s) :status (:status s)
   :comparisons (:comparisons s) :progress (progress cfg s)
   :matches (vec (pmap #(property-card store %) (take shown-matches matches)))})

(defn results [store cfg visitor-id session-id]
  (let [s (get-session store visitor-id session-id)]
    (present store cfg s (if (= "finished" (:status s)) (:top_matches s) (ranked store s)))))

(defn finish! [store cfg visitor-id session-id]
  (let [s (get-session store visitor-id session-id)
        changes {:status "finished" :finished_at (u/now) :top_matches (ranked store s)}]
    (store/update-session! store s changes)
    (present store cfg (merge s changes) (:top_matches changes))))

(defn delete! [store visitor-id session-id]
  (store/update-session! store (get-session store visitor-id session-id) {:deleted true})
  {:ok true})

(defn summary [cfg s]
  {:id (:id s) :label (:label s) :status (:status s) :comparisons (:comparisons s)
   :pool_size (count (:pool s)) :filters (:filters s) :progress (progress cfg s)
   :created_at (:created_at s) :updated_at (:updated_at s)})

(defn list-sessions [store cfg visitor-id]
  (for [s (take 50 (store/list-sessions store visitor-id))]
    (assoc (summary cfg s)
           :top_matches_preview (when (= "finished" (:status s))
                                  (vec (for [{:keys [rank photo_id]} (take 3 (:top_matches s))]
                                         {:rank rank :photo (photo-path photo_id)}))))))
