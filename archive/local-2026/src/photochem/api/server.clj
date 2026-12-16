(ns photochem.api.server
  (:require [clojure.string :as str]
            [clojure.tools.cli :as cli]
            [clojure.tools.logging :as log]
            [io.pedestal.connector :as conn]
            [io.pedestal.http.jetty :as jetty]
            [io.pedestal.interceptor :as interceptor]
            [photochem.api.routes :as routes]
            [photochem.config :as config]
            [photochem.system :as system]
            [photochem.util :as u]))

(defn inject-system [sys]
  (interceptor/interceptor
   {:name ::inject-system
    :enter (fn [ctx] (assoc-in ctx [:request :photochem/sys] sys))}))

(def api-error-handler
  (interceptor/interceptor
   {:name ::errors
    :error (fn [ctx ex]
             (let [data (ex-data ex)
                   cause (or (some-> data :exception ex-data) data)]
               (if-let [status (:http/status cause)]
                 (assoc ctx :response {:status status
                                       :headers {"Content-Type" "application/json"}
                                       :body (u/->json {:error (or (:http/message cause) "error")})})
                 (do (log/error ex "Unhandled API error")
                     (assoc ctx :response {:status 500
                                           :headers {"Content-Type" "application/json"}
                                           :body (u/->json {:error "internal error"})})))))}))

(def csp
  (str "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
       "img-src 'self' data: https://*.tile.openstreetmap.org; connect-src 'self'; "
       "object-src 'none'; frame-ancestors 'none'; base-uri 'self'"))

(def same-origin
  "Same-origin requests aren't CORS: when Origin matches the Host header (e.g. the app served
   through a tunnel or a domain), drop Origin so the allow-list only governs cross-origin dev."
  (interceptor/interceptor
   {:name ::same-origin
    :enter (fn [ctx]
             (let [{:strs [origin host]} (get-in ctx [:request :headers])
                   origin-host (some->> origin (re-find #"^[a-z]+://([^/]+)") second)]
               (cond-> ctx
                 (and origin-host host (= (str/lower-case origin-host) (str/lower-case host)))
                 (update-in [:request :headers] dissoc "origin"))))}))

(defn connector-map [sys]
  (let [{:keys [host port allowed-origins]} (get-in sys [:config :http])]
    (-> (conn/default-connector-map host port)
        (conn/with-interceptors [same-origin])
        (conn/with-default-interceptors :allowed-origins {:allowed-origins (set allowed-origins)
                                                          :creds true}
          :secure-headers {:content-security-policy-settings csp
                                                         ;; local http deployment: no HSTS
                           :hsts-settings nil})
        (conn/with-interceptors [api-error-handler (inject-system sys)])
        (conn/with-routes (routes/routes sys) (routes/asset-routes)))))

(defn create-connector [sys]
  (jetty/create-connector (connector-map sys) nil))

(def options
  [["-h" "--help"]])

(defn run [args]
  (let [{:keys [options summary]} (cli/parse-opts args options)]
    (if (:help options)
      (do (println "photochem api\n" summary) 0)
      (let [cfg (config/load-config)
            sys (system/start cfg #{:mongo :queue})
            c (create-connector sys)]
        (conn/start! c)
        (log/info "API listening on" (get-in cfg [:http :host]) (get-in cfg [:http :port]))
        @(promise)))))
