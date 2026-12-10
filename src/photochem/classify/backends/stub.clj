(ns photochem.classify.backends.stub
  "Instant deterministic classifier for tests and fast end-to-end runs: trusts source tags
   where present, otherwise picks a comparable category from a hash of the photo id."
  (:require [photochem.classify.protocol :as p]
            [photochem.classify.taxonomy :as tax]))

(def cycle-cats ["kitchen" "bedroom" "bathroom" "living_room" "dining_room" "basement"])

(defrecord Stub [id]
  p/Classifier
  (classify [_ photo _ {:keys [position]}]
    (let [{:keys [category exterior?]} (tax/tag-category (:source_labels photo))
          h (Math/abs (long (hash (:_id photo))))
          category (if (or (nil? category) (= "other" category)) (nth cycle-cats (mod h (count cycle-cats))) category)
          subtype (case category
                    ("bedroom" "bathroom") (if (< (or position 99) 12) "primary" "secondary")
                    "basement" (if (even? h) "finished" "unfinished")
                    "none")]
      {:category category :subtype subtype :exterior (boolean exterior?) :has_text false
       :confidence 0.9 :raw {:stub true}})))

(defn create [id _] (->Stub id))
