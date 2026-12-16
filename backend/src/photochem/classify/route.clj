(ns photochem.classify.route
  "Decides which queue lane a downloaded photo goes to, from the configured pipeline."
  (:require [photochem.classify.taxonomy :as tax]))

(defn step-applies?
  "Whether a pipeline step's :when rule matches the photo (without running the classifier)."
  [{:keys [when]} photo]
  (case when
    :always true
    :tag-decides (boolean (:decides? (tax/tag-category (:source_labels photo))))
    false))

(defn first-step [pipeline photo]
  (first (filter #(step-applies? % photo) pipeline)))

(defn lane-for [{:keys [pipeline lanes]} photo]
  (let [step (first-step pipeline photo)]
    (get lanes (:classifier step) "default")))
