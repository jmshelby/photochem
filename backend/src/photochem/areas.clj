(ns photochem.areas
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def data (delay (edn/read-string (slurp (io/resource "areas.edn")))))

(defn area [id] (get-in @data [:areas id]))
(defn group [id] (get-in @data [:groups id]))

(defn resolve-areas
  "Area or group id -> seq of [id area-map]."
  [id]
  (if-let [g (group id)]
    (map (juxt identity area) (:areas g))
    (when-let [a (area id)] [[id a]])))

(defn all-presets
  "For the UI: groups first, then areas, each {:id :name :center :radius-km}."
  []
  (concat (for [[id g] (:groups @data)] (assoc (select-keys g [:name :center :radius-km]) :id id :group? true))
          (sort-by :name (for [[id a] (:areas @data)] (assoc (select-keys a [:name :center :radius-km]) :id id)))))
