(ns photochem.discover.session
  "Discovery sessions: a pool of homes from the user's filters, a sequence of blind
   side-by-side room comparisons, and a ranking of their top matches.
   Everything is persisted so refreshes never lose the user's place."
  (:require [clojure.string :as str]
            [photochem.areas :as areas]
            [photochem.classify.taxonomy :as tax]
            [photochem.db :as db]
            [photochem.discover.pairing :as pairing]
            [photochem.discover.ranking :as ranking]
            [photochem.util :as u])
  (:import (java.util Random)))

(defn http-error [status msg] (ex-info msg {:http/status status :http/message msg}))

;; ------------------------------------------------------------------ filters

(defn- num-or-nil [x] (u/parse-double* x))

(defn normalize-filters
  "Accepts either an :area preset id or :center [lng lat] + :radius_km."
  [{:keys [area center radius_km price_min price_max beds_min baths_min sqft_min sqft_max property_types]}]
  (let [preset (when area (or (areas/area area) (areas/group area)))
        center (or (some->> center (mapv num-or-nil)) (:center preset))
        radius (or (num-or-nil radius_km) (:radius-km preset))]
    (when-not (and (= 2 (count center)) (every? number? center) (number? radius) (pos? radius))
      (throw (http-error 400 "An area preset or a center and radius are required")))
    (u/remove-nils
     {:area (when preset area)
      :area_name (:name preset)
      :center center
      :radius_km (min 100.0 (double radius))
      :price_min (num-or-nil price_min) :price_max (num-or-nil price_max)
      :beds_min (num-or-nil beds_min) :baths_min (num-or-nil baths_min)
      :sqft_min (num-or-nil sqft_min) :sqft_max (num-or-nil sqft_max)
      :property_types (seq (remove str/blank? property_types))})))

(defn- range-q [lo hi]
  (not-empty (u/remove-nils {:$gte lo :$lte hi})))

(defn pool-query [{:keys [center radius_km price_min price_max beds_min baths_min sqft_min sqft_max property_types]}
                  min-categories]
  (u/remove-nils
   {:location {:$geoWithin {:$centerSphere [center (/ radius_km 6378.1)]}}
    :status "active"
    :price (range-q price_min price_max)
    :beds (range-q beds_min nil)
    :baths (range-q baths_min nil)
    :sqft (range-q sqft_min sqft_max)
    :property_type (when property_types {:$in (vec property_types)})
    (keyword (str "comparable_categories." (dec min-categories))) {:$exists true}}))

(defn preview [mongo cfg filters]
  (let [f (normalize-filters filters)
        q (pool-query f (get-in cfg [:discover :min-categories]))
        cats (db/aggregate mongo :properties
                           [{:$match q}
                            {:$unwind "$comparable_categories"}
                            {:$group {:_id "$comparable_categories" :n {:$sum 1}}}])]
    {:count (db/count-docs mongo :properties q)
     :min_pool (get-in cfg [:discover :min-pool])
     :categories (into (sorted-map) (map (juxt :_id :n)) cats)}))

(defn- money [x] (when x (if (>= x 1e6) (format "$%.1fM" (/ x 1e6)) (format "$%dk" (long (/ x 1000))))))

(defn label-for [{:keys [area_name price_min price_max beds_min]}]
  (str/join " · " (remove nil? [(or area_name "Custom area")
                                (cond (and price_min price_max) (str (money price_min) "–" (money price_max))
                                      price_min (str (money price_min) "+")
                                      price_max (str "up to " (money price_max)))
                                (when beds_min (str (long beds_min) "+ bd"))])))

;; ------------------------------------------------------------------ lifecycle

(defn create! [mongo cfg visitor-id filters]
  (let [{:keys [pool-size min-pool min-categories]} (:discover cfg)
        f (normalize-filters filters)
        pool (db/aggregate mongo :properties [{:$match (pool-query f min-categories)}
                                              {:$sample {:size pool-size}}
                                              {:$project {:comparable_categories 1}}])]
    (when (< (count pool) min-pool)
      (throw (http-error 422 (str "Only " (count pool) " homes match these filters yet — widen the search"))))
    (let [now (u/now)
          s {:_id (u/uuid) :visitor_id visitor-id :label (label-for f) :filters f
             :pool (mapv :_id pool)
             :categories (into {} (map (juxt :_id :comparable_categories)) pool)
             :ratings {} :recent [] :shown_photos []
             :status "in_progress" :comparisons 0 :skips 0
             :seed (rand-int Integer/MAX_VALUE)
             :created_at now :updated_at now}]
      (db/insert-one! mongo :sessions s)
      s)))

(defn get-session
  "Visitor-scoped fetch; 404s for other visitors' sessions."
  [mongo visitor-id session-id]
  (or (db/find-one mongo :sessions {:_id session-id :visitor_id visitor-id :deleted {:$ne true}})
      (throw (http-error 404 "Session not found"))))

(defn- pairing-state [cfg {:keys [ratings categories recent]}]
  {:ratings (update-keys ratings name)
   :categories (into {} (for [[k v] categories] [(name k) (set v)]))
   :recent recent
   :target (get-in cfg [:discover :target-comparisons-per-house])})

(defn progress [cfg s]
  (pairing/progress (pairing-state cfg s)))

(defn done? [cfg s]
  (pairing/done? (pairing-state cfg s) (:comparisons s) (get-in cfg [:discover :max-comparisons])))

;; ------------------------------------------------------------------ comparisons

(defn- pick-photo
  "A comparable photo of the property for compare-key, preferring ones not yet shown."
  [mongo ^Random rng pid key shown]
  (let [photos (db/find-many mongo :photos {:property_id pid :classification.comparable true
                                            :classification.compare_key key}
                             {:projection {:_id 1}})
        fresh (remove (comp shown :_id) photos)
        pool (vec (if (seq fresh) fresh photos))]
    (when (seq pool) (:_id (nth pool (.nextInt rng (count pool)))))))

(defn- public-comparison [cfg s c]
  {:comparison_id (:_id c)
   :category (pairing/base-category (:key c))
   :category_label (let [[base sub] (str/split (:key c) #":")]
                     (str (when sub (str (str/capitalize sub) " ")) (str/lower-case (tax/category-labels base base))))
   :left {:img (str "/img/" (:token c) "/left")}
   :right {:img (str "/img/" (:token c) "/right")}
   :number (inc (:comparisons s))
   :progress (progress cfg s)})

(defn next-comparison!
  "Returns the pending comparison if unanswered (refresh-safe), otherwise creates the next one.
   {:done true} when the session has converged or no valid pair remains."
  [mongo cfg visitor-id session-id]
  (let [s (get-session mongo visitor-id session-id)
        pending (some->> (:pending_comparison_id s) (db/find-by-id mongo :comparisons))]
    (cond
      (and pending (nil? (:choice pending))) (public-comparison cfg s pending)
      (= "finished" (:status s)) {:done true :progress 1.0}
      (done? cfg s) {:done true :progress 1.0}
      :else
      (let [rng (Random. (+ (:seed s) (:comparisons s) (:skips s)))
            shown (set (:shown_photos s))
            state (pairing-state cfg s)
            pair (loop [tries 0]
                   (when (< tries 6)
                     (let [{:keys [a b key] :as p} (pairing/choose-pair rng state)]
                       (if-not p
                         nil
                         (let [pa (pick-photo mongo rng a key shown)
                               pb (pick-photo mongo rng b key shown)]
                           (if (and pa pb) (assoc p :pa pa :pb pb) (recur (inc tries))))))))]
        (if-not pair
          {:done true :progress (progress cfg s)}
          (let [c {:_id (u/uuid) :session_id session-id :token (u/uuid) :key (:key pair)
                   :left {:property_id (:a pair) :photo_id (:pa pair)}
                   :right {:property_id (:b pair) :photo_id (:pb pair)}
                   :shown_at (u/now)}]
            (db/insert-one! mongo :comparisons c)
            (db/update-one! mongo :sessions {:_id session-id}
                            {:$set {:pending_comparison_id (:_id c) :updated_at (u/now)}
                             :$push {:shown_photos {:$each [(:pa pair) (:pb pair)]}}})
            (public-comparison cfg s c)))))))

(defn answer!
  "Records a choice (left|right|skip). Idempotent: answering twice changes nothing."
  [mongo cfg visitor-id session-id comparison-id choice]
  (when-not (#{"left" "right" "skip"} choice) (throw (http-error 400 "choice must be left, right or skip")))
  (let [s (get-session mongo visitor-id session-id)
        c (db/find-one-and-update! mongo :comparisons
                                   {:_id comparison-id :session_id session-id :choice nil}
                                   {:$set {:choice choice :answered_at (u/now)}})]
    (if-not c
      (do (when-not (db/find-one mongo :comparisons {:_id comparison-id :session_id session-id})
            (throw (http-error 404 "Comparison not found")))
          {:ok true :duplicate true :progress (progress cfg s)})
      (let [a (get-in c [:left :property_id]) b (get-in c [:right :property_id])
            ratings (update-keys (:ratings s) name)
            ratings' (case choice
                       "left" (ranking/update-pair ratings a b)
                       "right" (ranking/update-pair ratings b a)
                       ratings)
            s' (db/find-one-and-update!
                mongo :sessions {:_id session-id}
                {:$set {:ratings ratings' :updated_at (u/now) :pending_comparison_id nil}
                 :$inc (if (= "skip" choice) {:skips 1} {:comparisons 1})
                 :$push {:recent {:$each [{:a a :b b :key (:key c)}] :$slice -20}}})]
        {:ok true :progress (progress cfg s') :comparisons (:comparisons s')
         :done (done? cfg s')}))))

;; ------------------------------------------------------------------ results

(defn- exterior-photo [mongo pid]
  (or (first (db/find-many mongo :photos {:property_id pid :classification.category "exterior_front"
                                          :status "classified"}
                           {:sort {:position 1} :limit 1 :projection {:_id 1}}))
      (first (db/find-many mongo :photos {:property_id pid :status {:$in ["classified" "downloaded"]}}
                           {:sort {:position 1} :limit 1 :projection {:_id 1}}))))

(defn compute-ranking
  "Bradley-Terry over all answered comparisons + per-category wins."
  [mongo s]
  (let [cs (db/find-many mongo :comparisons {:session_id (:_id s) :choice {:$in ["left" "right"]}})
        results (for [c cs]
                  (let [[w l] (if (= "left" (:choice c)) [:left :right] [:right :left])]
                    {:w (get-in c [w :property_id]) :l (get-in c [l :property_id]) :cat (pairing/base-category (:key c))}))
        compared (distinct (mapcat (juxt :w :l) results))
        strengths (ranking/bradley-terry compared (map (juxt :w :l) results))
        scores (ranking/scores-0-100 strengths)
        wins-by (group-by :w results)
        losses-by (group-by :l results)]
    (->> compared
         (sort-by (comp - strengths))
         (map-indexed
          (fn [i pid]
            {:property_id pid :rank (inc i) :score (get scores pid)
             :wins (count (wins-by pid)) :losses (count (losses-by pid))
             :loved (->> (wins-by pid) (map :cat) frequencies (sort-by (comp - val)) (map key) (take 3) vec)}))
         vec)))

(defn- property-card [mongo {:keys [property_id] :as r}]
  (let [p (db/find-by-id mongo :properties property_id)
        ext (exterior-photo mongo property_id)]
    (merge r
           {:price (:price p) :beds (:beds p) :baths (:baths p) :sqft (:sqft p)
            :address (select-keys (:address p) [:line :city :state :zip])
            :url (:url (first (:sources p)))
            :photo (when ext (str "/api/photos/" (:_id ext) "/file"))
            :loved_labels (mapv #(tax/category-labels % %) (:loved r))})))

(defn results [mongo cfg visitor-id session-id & {:keys [limit] :or {limit 10}}]
  (let [s (get-session mongo visitor-id session-id)
        ranking (if (and (= "finished" (:status s)) (:top_matches s))
                  (:top_matches s)
                  (compute-ranking mongo s))]
    {:session_id session-id :label (:label s) :status (:status s)
     :comparisons (:comparisons s) :progress (progress cfg s)
     :matches (mapv #(property-card mongo %) (take limit ranking))}))

(defn finish! [mongo cfg visitor-id session-id]
  (let [s (get-session mongo visitor-id session-id)
        ranking (compute-ranking mongo s)]
    (db/update-one! mongo :sessions {:_id session-id}
                    {:$set {:status "finished" :finished_at (u/now) :updated_at (u/now)
                            :top_matches ranking}})
    (results mongo cfg visitor-id session-id)))

(defn delete! [mongo visitor-id session-id]
  (get-session mongo visitor-id session-id)
  (db/update-one! mongo :sessions {:_id session-id} {:$set {:deleted true :updated_at (u/now)}})
  {:ok true})

(defn list-sessions [mongo cfg visitor-id]
  (for [s (db/find-many mongo :sessions {:visitor_id visitor-id :deleted {:$ne true}}
                        {:sort {:updated_at -1} :limit 50
                         :projection {:ratings 1 :categories 1 :label 1 :status 1 :comparisons 1
                                      :created_at 1 :updated_at 1 :top_matches {:$slice 3} :filters 1}})]
    {:id (:_id s) :label (:label s) :status (:status s) :comparisons (:comparisons s)
     :progress (progress cfg s) :created_at (str (:created_at s)) :updated_at (str (:updated_at s))
     :top_matches_preview (when (= "finished" (:status s))
                            (vec (for [m (:top_matches s)]
                                   {:rank (:rank m)
                                    :photo (some->> (exterior-photo mongo (:property_id m)) :_id
                                                    (#(str "/api/photos/" % "/file")))})))}))

(defn image-for-token
  "Photo id behind an opaque comparison image URL."
  [mongo token side]
  (when-let [c (db/find-one mongo :comparisons {:token token})]
    (get-in c [(if (= "left" side) :left :right) :photo_id])))
