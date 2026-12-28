(ns photochem.api.visitor
  "Anonymous visitors: there are no logins. The visitor id travels as an HMAC-signed token in an
   HttpOnly cookie. The UI keeps a copy in localStorage and sends it in X-Visitor-Id, so a visitor
   whose cookie disappears (Safari does that) gets their sessions back."
  (:require [clojure.string :as str]
            [photochem.util :as u])
  (:import (java.security MessageDigest SecureRandom)
           (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(def cookie-name "pc_vid")

(defn new-secret []
  (let [bs (byte-array 32)]
    (.nextBytes (SecureRandom.) bs)
    (u/hex bs)))

(defn- utf8 ^bytes [^String s] (.getBytes s "UTF-8"))

(defn- hmac [secret s]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. (utf8 secret) "HmacSHA256"))
    (subs (u/hex (.doFinal mac (utf8 s))) 0 32)))

(defn sign [secret id] (str id "." (hmac secret id)))

(defn verify
  "The visitor id of a token we signed, or nil."
  [secret token]
  (let [[id sig] (some-> token (str/split #"\." 2))]
    (when (and (not (str/blank? id)) sig (MessageDigest/isEqual (utf8 sig) (utf8 (hmac secret id))))
      id)))

(defn- cookie-token [{:keys [headers]}]
  (some->> (get headers "cookie")
           (re-find (re-pattern (str "(?:^|;\\s*)" cookie-name "=([^;]+)")))
           second))

(defn- set-cookie [token]
  (str cookie-name "=" token "; Path=/; Max-Age=31536000; Secure; HttpOnly; SameSite=Lax"))

(defn wrap
  "Handler that adds :visitor-id to the request, a new one for a new visitor."
  [handler secret]
  (fn [request]
    (let [from-cookie (verify secret (cookie-token request))
          id (or from-cookie (verify secret (get-in request [:headers "x-visitor-id"])) (u/uuid))
          token (sign secret id)]
      (-> (handler (assoc request :visitor-id id))
          (assoc-in [:headers "X-Visitor-Token"] token)
          (cond-> (nil? from-cookie) (assoc-in [:headers "Set-Cookie"] (set-cookie token)))))))
