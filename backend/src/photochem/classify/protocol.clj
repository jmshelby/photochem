(ns photochem.classify.protocol
  "Contract for room classifiers. Backends are pluggable (see classify.registry) and
   configured per instance in config.edn under [:classify :classifiers]."
  (:require [malli.core :as m]
            [malli.error :as me]
            [photochem.classify.taxonomy :as tax]))

(defprotocol Classifier
  (classify [c photo image-bytes ctx]
    "Returns a Classification map. photo is the Mongo photo doc; image-bytes may be nil for
     backends that don't look at pixels (e.g. source tags). ctx: {:listing-text :position :photo-count}"))

(def Classification
  [:map
   [:category (into [:enum] tax/categories)]
   [:subtype (into [:enum] tax/subtypes)]
   [:exterior :boolean]
   [:has_text :boolean]
   [:confidence [:double {:min 0.0 :max 1.0}]]
   [:raw {:optional true} :any]])

(def valid? (m/validator Classification))
(defn explain [c] (me/humanize (m/explain Classification c)))
