(ns photochem.system
  "Integrant components. Each process role starts the subset of components it needs."
  (:require [integrant.core :as ig]
            [photochem.config :as config]
            [photochem.db :as db]
            [photochem.db.indexes :as indexes]
            [photochem.queue :as queue]))

(defmethod ig/init-key :photochem/config [_ cfg] cfg)

(defmethod ig/init-key :photochem/mongo [_ {:keys [config]}]
  (let [m (db/connect (:mongo config))]
    (indexes/ensure-indexes! m)
    m))
(defmethod ig/halt-key! :photochem/mongo [_ m] (db/close m))

(defmethod ig/init-key :photochem/queue [_ {:keys [config]}]
  (queue/connect (:rabbit config)))
(defmethod ig/halt-key! :photochem/queue [_ q] (queue/close q))

(defn system-config
  "components: set of #{:mongo :queue}. Extra component maps can be merged by callers."
  [cfg components]
  (cond-> {:photochem/config cfg}
    (components :mongo) (assoc :photochem/mongo {:config (ig/ref :photochem/config)})
    (components :queue) (assoc :photochem/queue {:config (ig/ref :photochem/config)})))

(defn start
  ([components] (start (config/load-config) components))
  ([cfg components] (start cfg components {}))
  ([cfg components extra]
   (let [sys (ig/init (merge (system-config cfg components) extra))]
     {:system sys
      :config cfg
      :mongo (:photochem/mongo sys)
      :queue (:photochem/queue sys)})))

(defn stop [{:keys [system]}]
  (when system (ig/halt! system)))

(defmacro with-system
  "Binds sym to a started system map {:config :mongo :queue ...} and halts it afterwards."
  [[sym components & [cfg]] & body]
  `(let [~sym (start (or ~cfg (config/load-config)) ~components)]
     (try ~@body (finally (stop ~sym)))))
