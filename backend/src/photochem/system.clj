(ns photochem.system
  "Integrant components. Each process role starts the subset of components it needs."
  (:require [integrant.core :as ig]
            [photochem.config :as config]
            [photochem.store.client :as client]))

(defmethod ig/init-key :photochem/config [_ cfg] cfg)

(defmethod ig/init-key :photochem/store [_ {:keys [config]}]
  (client/connect (cond-> (:store config)
                    (= "local" (:stage config)) (assoc :emulator (:emulator config)))))
(defmethod ig/halt-key! :photochem/store [_ s] (client/close s))

(defn system-config
  "components: set of #{:store}. Extra component maps can be merged by callers."
  [cfg components]
  (cond-> {:photochem/config cfg}
    (components :store) (assoc :photochem/store {:config (ig/ref :photochem/config)})))

(defn start
  ([components] (start (config/load-config) components))
  ([cfg components]
   (let [sys (ig/init (system-config cfg components))]
     {:system sys :config cfg :store (:photochem/store sys)})))

(defn stop [{:keys [system]}]
  (when system (ig/halt! system)))
