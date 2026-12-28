(ns photochem.aws.handlers.api
  "Lambda: the app's API and photos (photochem.api.routes), behind an API Gateway HTTP API
   (payload format 2.0) and CloudFront."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [photochem.api.photos :as photos]
            [photochem.api.routes :as routes]
            ;; compiled ahead of time with the handler; the registry only resolves it
            [photochem.sources.realtor]
            [photochem.system :as system]
            [photochem.util :as u])
  (:import (java.io InputStream OutputStream)
           (java.util Base64))
  (:gen-class
   :implements [com.amazonaws.services.lambda.runtime.RequestStreamHandler]
   :init init))

(set! *warn-on-reflection* true)

(defn ->request [{:keys [rawPath headers cookies queryStringParameters body isBase64Encoded requestContext]}]
  {:method (keyword (str/lower-case (get-in requestContext [:http :method])))
   :path rawPath
   :query queryStringParameters
   ;; header names come in lower case, cookies apart
   :headers (cond-> (update-keys headers name)
              (seq cookies) (assoc "cookie" (str/join "; " cookies)))
   :body (if (and body isBase64Encoded)
           (String. (.decode (Base64/getDecoder) ^String body) "UTF-8")
           body)})

(defn ->response [{:keys [status headers body]}]
  (let [cookie (get headers "Set-Cookie")
        binary? (bytes? body)]
    (cond-> {:statusCode status
             :headers (dissoc headers "Set-Cookie")
             :isBase64Encoded binary?
             :body (if binary? (.encodeToString (Base64/getEncoder) ^bytes body) body)}
      cookie (assoc :cookies [cookie]))))

(def ^:private handler
  (delay (routes/handler (assoc (system/start #{:store}) :client (photos/create-client)))))

(defn handle [handler ^InputStream in ^OutputStream out]
  (let [t0 (System/nanoTime)
        request (->request (u/<-json (slurp in)))
        response (handler request)]
    (.write out (.getBytes (u/->json (->response response)) "UTF-8"))
    (log/info (name (:method request)) (:path request) (:status response)
              (str (quot (- (System/nanoTime) t0) 1000000) "ms"))))

(defn -init
  "Lambda creates the handler before SnapStart takes its snapshot. Reading a pool and a visitor's
   sessions here loads most of what requests use."
  []
  (doseq [[path query] [["/api/areas" {}]
                        ["/api/pool/preview" {:area "parker"}]
                        ["/api/sessions" {}]
                        ["/api/sessions/none/next" {}]
                        ["/img/none/left" {}]]]
    (->response (@handler {:method :get :path path :query query :headers {}})))
  [[] nil])

(defn -handleRequest [_ in out _context]
  (handle @handler in out))
