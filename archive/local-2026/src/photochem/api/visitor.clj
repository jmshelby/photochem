(ns photochem.api.visitor
  "Anonymous visitors (no logins in v1). The visitor id travels as an HMAC-signed token in
   an HttpOnly cookie; the UI mirrors the token in localStorage and sends it back in
   X-Visitor-Id if the cookie disappears (e.g. Safari ITP), so the visitor is re-adopted."
  (:require [clojure.string :as str]
            [io.pedestal.interceptor :as interceptor]
            [photochem.db :as db]
            [photochem.util :as u])
  (:import (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(def cookie-name "pc_vid")

(defn- hmac [^String secret ^String s]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. (.getBytes secret "UTF-8") "HmacSHA256"))
    (subs (u/hex (.doFinal mac (.getBytes s "UTF-8"))) 0 32)))

(defn sign [secret id] (str id "." (hmac secret id)))

(defn verify [secret token]
  (when (string? token)
    (let [[id sig] (str/split token #"\." 2)]
      (when (and id sig (= sig (hmac secret id))) id))))

(defn- cookie-value [request]
  (some->> (get-in request [:headers "cookie"])
           (re-find (re-pattern (str "(?:^|;\\s*)" cookie-name "=([^;]+)")))
           second))

(defn set-cookie [token]
  (str cookie-name "=" token "; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax"))

(defn interceptor [mongo secret]
  (interceptor/interceptor
   {:name ::visitor
    :enter (fn [{:keys [request] :as ctx}]
             (let [from-cookie (verify secret (cookie-value request))
                   from-header (verify secret (get-in request [:headers "x-visitor-id"]))
                   id (or from-cookie from-header)
                   new? (nil? id)
                   id (or id (u/uuid))]
               (if new?
                 (db/insert-one! mongo :visitors {:_id id :created_at (u/now) :last_seen_at (u/now)})
                 (db/update-one! mongo :visitors {:_id id} {:$set {:last_seen_at (u/now)}} {:upsert? true}))
               (-> ctx
                   (assoc-in [:request :visitor-id] id)
                   (assoc ::issue-cookie? (nil? from-cookie)))))
    :leave (fn [{:keys [request response] :as ctx}]
             (let [token (sign secret (:visitor-id request))]
               (cond-> (assoc-in ctx [:response :headers "X-Visitor-Token"] token)
                 (and (::issue-cookie? ctx) response)
                 (assoc-in [:response :headers "Set-Cookie"] (set-cookie token)))))}))
