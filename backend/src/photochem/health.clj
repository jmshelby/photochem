(ns photochem.health
  (:require [clojure.tools.logging :as log]
            [photochem.store :as store]))

(defn check
  "Can this process read its table? Used by the local server and the health Lambda."
  [{:keys [config] s :store}]
  (let [ok (try (store/get-setting s "health") true
                (catch Exception e (log/error e "Health check failed") false))]
    {:ok ok :stage (:stage config)}))
