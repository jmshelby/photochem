(ns photochem.db.indexes
  (:require [photochem.db :as db]))

(def collections
  [:properties :source_listings :photos :visitors :sessions :comparisons :crawl_runs])

(defn ensure-indexes! [mongo]
  ;; properties
  (db/create-index! mongo :properties (array-map :location "2dsphere" :status 1 :price 1 :beds 1 :sqft 1)
                    {:name "geo_filters"})
  (db/create-index! mongo :properties {:mls_key 1} {:unique? true :sparse? true :name "mls_key"})
  (db/create-index! mongo :properties {:address.normalized 1} {:name "address_norm"})
  (db/create-index! mongo :properties {:run_tag 1} {:sparse? true})
  ;; source listings
  (db/create-index! mongo :source_listings (array-map :source 1 :source_id 1) {:unique? true})
  (db/create-index! mongo :source_listings {:property_id 1})
  ;; photos
  (db/create-index! mongo :photos {:source_url 1} {:unique? true :sparse? true})
  (db/create-index! mongo :photos (array-map :property_id 1 :position 1))
  (db/create-index! mongo :photos (array-map :property_id 1 :classification.category 1))
  (db/create-index! mongo :photos {:status 1})
  (db/create-index! mongo :photos {:sha256 1} {:sparse? true})
  (db/create-index! mongo :photos {:run_tag 1} {:sparse? true})
  ;; sessions
  (db/create-index! mongo :sessions (array-map :visitor_id 1 :updated_at -1))
  (db/create-index! mongo :comparisons (array-map :session_id 1 :shown_at 1))
  (db/create-index! mongo :comparisons {:token 1})
  :ok)
