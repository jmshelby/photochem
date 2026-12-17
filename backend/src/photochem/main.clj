(ns photochem.main
  "Runs photochem locally against the AWS emulator: docker compose up --build --wait"
  (:require [clojure.tools.logging :as log]
            [io.pedestal.connector :as conn]
            [io.pedestal.http.jetty :as jetty]
            [photochem.config :as config]
            [photochem.health :as health]
            [photochem.store.table :as table]
            [photochem.system :as system]
            [photochem.util :as u]))

(defn- health-handler [sys]
  (fn [_]
    (let [h (health/check sys)]
      {:status (if (:ok h) 200 503)
       :headers {"Content-Type" "application/json"}
       :body (u/->json h)})))

(defn start-server [sys {:keys [host port]}]
  (-> (conn/default-connector-map host port)
      (conn/with-default-interceptors)
      (conn/with-routes #{["/health" :get (health-handler sys) :route-name ::health]})
      (jetty/create-connector nil)
      conn/start!))

(defn stop-server [server] (conn/stop! server))

(defn -main [& _]
  (try
    (let [{:keys [stage http] :as cfg} (config/load-config)]
      (when-not (= "local" stage)
        (throw (ex-info "This only runs the local stage; deployed stages run on Lambda" {:stage stage})))
      (let [sys (system/start cfg #{:store})]
        ;; the emulator forgets everything when it restarts
        (when (table/create! (:store sys)) (log/info "Created table" (get-in cfg [:store :table])))
        (start-server sys http)
        (log/info (str "Listening on http://localhost:" (:port http)))
        @(promise)))
    (catch Exception e
      ;; integrant wraps the reason, such as the emulator not running
      (log/error (ex-message (last (take-while some? (iterate ex-cause e)))))
      (System/exit 1))))
