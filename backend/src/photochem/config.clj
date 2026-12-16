(ns photochem.config
  (:require [aero.core :as aero]
            [clojure.java.io :as io]))

(defn profile []
  (keyword (or (System/getenv "PHOTOCHEM_PROFILE") "default")))

(defn load-config
  ([] (load-config (profile)))
  ([profile]
   (aero/read-config (io/resource "config.edn") {:profile profile})))
