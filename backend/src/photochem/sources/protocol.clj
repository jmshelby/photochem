(ns photochem.sources.protocol
  "The contract every listing source implements. Sources are pluggable and can be
   combined in one crawl; everything downstream only sees NormalizedListing maps."
  (:require [malli.core :as m]
            [malli.error :as me]))

(defprotocol Source
  (source-name [src] "Stable string id, e.g. \"realtor\".")
  (search [src query opts]
    "Returns a lazy seq of NormalizedListing maps for query, which is one of
     {:location \"Parker, CO\"} | {:zip \"80134\"} | {:bbox [w s e n]}.
     opts: {:limit n}. Implementations page lazily so callers can stop early.")
  (photo-url [src source-url size]
    "Turns a stored photo source-url into a fetchable URL for size (:small | :large | :original).")
  (supports? [src query-kind] "Whether this source can search by :location, :zip or :bbox."))

(def NormalizedPhoto
  [:map
   [:url :string]
   [:position :int]
   [:source-labels [:vector :string]]
   [:title {:optional true} [:maybe :string]]])

(def NormalizedListing
  [:map
   [:source :string]
   [:source-id :string]
   [:url [:maybe :string]]
   [:status [:enum "active" "pending" "contingent" "sold" "off_market"]]
   [:price [:maybe number?]]
   [:beds [:maybe number?]]
   [:baths [:maybe number?]]
   [:sqft [:maybe number?]]
   [:lot-sqft {:optional true} [:maybe number?]]
   [:year-built {:optional true} [:maybe number?]]
   [:property-type {:optional true} [:maybe :string]]
   [:description {:optional true} [:maybe :string]]
   [:address [:map
              [:line [:maybe :string]]
              [:city [:maybe :string]]
              [:state [:maybe :string]]
              [:zip [:maybe :string]]]]
   [:location [:maybe [:tuple number? number?]]]
   [:mls {:optional true} [:maybe [:map [:name [:maybe :string]] [:id [:maybe :string]]]]]
   [:photos [:vector NormalizedPhoto]]])

(def valid-listing? (m/validator NormalizedListing))

(defn explain-listing [l]
  (me/humanize (m/explain NormalizedListing l)))
