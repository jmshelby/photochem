(ns photochem.classify.vlm
  "Shared helpers for vision-language-model backends: prompt rendering, JSON schema,
   response parsing/validation."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [photochem.classify.protocol :as p]
            [photochem.classify.taxonomy :as tax]
            [photochem.photos.store :as store]
            [photochem.util :as u])
  (:import (java.util Base64)))

(def schema
  {:type "object"
   :properties {:category {:type "string" :enum tax/categories}
                :subtype {:type "string" :enum tax/subtypes}
                :shows_house_exterior {:type "boolean"}
                :has_readable_text {:type "boolean"}
                :confidence {:type "number"}}
   :required ["category" "subtype" "shows_house_exterior" "has_readable_text" "confidence"]})

(defn render-prompt [template {:keys [position photo-count]}]
  (-> (slurp (io/resource template))
      (str/replace "{{categories}}" (str/join ", " tax/categories))
      (str/replace "{{context}}" (if position
                                   (str "This is photo " (inc position) (when photo-count (str " of " photo-count))
                                        " in the listing.")
                                   ""))))

(defn image-b64 [^bytes bs width]
  (.encodeToString (Base64/getEncoder) (store/resize-jpeg bs (or width 480))))

(defn- extract-json [^String s]
  (let [s (str/trim (or s ""))
        start (str/index-of s "{")
        end (str/last-index-of s "}")]
    (when (and start end (> end start)) (subs s start (inc end)))))

(defn parse-result
  "Model text -> Classification, or throws ex-info with :retryable true."
  [text]
  (let [m (try (u/<-json (extract-json text)) (catch Exception _ nil))
        category (some-> (:category m) str str/lower-case (str/replace #"[\s-]+" "_"))
        category (if (some #{category} tax/categories) category nil)
        subtype (let [s (some-> (:subtype m) str str/lower-case)] (if (some #{s} tax/subtypes) s "none"))
        result {:category category
                :subtype (if (contains? (tax/subtype-categories category) subtype) subtype "none")
                :exterior (boolean (:shows_house_exterior m))
                :has_text (boolean (:has_readable_text m))
                :confidence (let [c (u/parse-double* (:confidence m))]
                              (double (cond (nil? c) 0.5 (> c 1.0) (min 1.0 (/ c 100.0)) (neg? c) 0.0 :else c)))
                :raw {:text (when text (subs text 0 (min 500 (count text))))}}]
    (if (p/valid? result)
      result
      (throw (ex-info "Model returned an unusable classification" {:retryable true :text text
                                                                   :problems (p/explain result)})))))

(defn with-retry
  "Calls f up to n times while it throws a retryable ex-info."
  [n f]
  (loop [i 1]
    (let [r (try (f) (catch clojure.lang.ExceptionInfo e
                       (if (and (:retryable (ex-data e)) (< i n)) ::retry (throw e))))]
      (if (= r ::retry) (recur (inc i)) r))))
