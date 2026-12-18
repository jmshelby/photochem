(ns photochem.sources.protocol
  "The contract every listing source implements. The crawler pages through a source's homes
   by box, compares the entries with what it stored, and asks for the listings of new and
   changed ones; everything downstream only sees NormalizedListing maps."
  (:require [malli.core :as m]
            [malli.error :as me]))

(defprotocol Source
  (source-name [src] "Stable string id, e.g. \"realtor\".")
  (inventory-page [src box cursor]
    "One page of the homes for sale in box [w s e n]; cursor is nil for the first page.
     Returns {:total n :entries [Entry] :next cursor-or-nil}. :total counts what the box holds,
     and is over the source's box limit when the box has to be split to see all of it.")
  (changes-page [src box cursor]
    "Like inventory-page, most recently changed first. nil when the source can't list changes.")
  (listings [src entries]
    "The NormalizedListings of entries. Homes the source no longer lists are left out.")
  (photo-url [src source-url size]
    "Turns a stored photo source-url into a fetchable URL for size (:small | :large | :original)."))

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
   ;; changes whenever the listing does: compared with the stored one to skip unchanged homes
   [:version {:optional true} [:maybe :string]]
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

(def Entry
  "A home in an inventory or changes page: enough to tell whether it changed. Sources whose
   pages carry everything (Redfin) add the whole :listing."
  [:map
   [:source-id :string]
   [:version [:maybe :string]]
   [:price [:maybe number?]]
   [:status :string]
   [:location [:maybe [:tuple number? number?]]]
   [:listing {:optional true} NormalizedListing]])

(def valid-entry? (m/validator Entry))

(defn explain-listing [l]
  (me/humanize (m/explain NormalizedListing l)))
