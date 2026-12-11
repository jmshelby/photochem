(ns photochem.api.common
  (:require [photochem.util :as u]))

(defn json
  ([body] (json 200 body))
  ([status body]
   {:status status
    :headers {"Content-Type" "application/json; charset=utf-8"
              "Cache-Control" "no-store"}
    :body (u/->json body)}))

(defn not-found
  ([] (not-found "Not found"))
  ([msg] (json 404 {:error msg})))

(defn bad-request [msg & [data]] (json 400 (merge {:error msg} data)))

(defn sys [request] (:photochem/sys request))
(defn mongo [request] (:mongo (sys request)))
(defn config [request] (:config (sys request)))
(defn body [request] (or (:json-params request) {}))
