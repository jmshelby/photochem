(ns photochem.classify.backends.source-tags
  "No model: maps the source's own photo tags (Realtor.com) onto our taxonomy."
  (:require [photochem.classify.protocol :as p]
            [photochem.classify.taxonomy :as tax]))

(defrecord SourceTags [id]
  p/Classifier
  (classify [_ photo _ _]
    (if-let [{:keys [category exterior?]} (tax/tag-category (:source_labels photo))]
      {:category category :subtype "none" :exterior (boolean exterior?)
       :has_text (= "floorplan" category) :confidence 0.95
       :raw {:labels (:source_labels photo)}}
      (throw (ex-info "No mappable source tag" {:labels (:source_labels photo)})))))

(defn create [id _] (->SourceTags id))
