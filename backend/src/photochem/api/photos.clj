(ns photochem.api.photos
  "Photos, fetched from the listing site when someone first looks at one. CloudFront keeps them.
   The response says nothing about where a photo came from."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [hato.client :as hc]
            [photochem.sources.protocol :as p]
            [photochem.sources.registry :as registry])
  (:import (java.net URI)))

(defn create-client []
  ;; a redirect could lead anywhere
  (hc/build-http-client {:connect-timeout 5000 :redirect-policy :never}))

(defn allowed?
  "Whether url is https on one of the photo hosts, or a subdomain of one."
  [hosts url]
  (let [uri (URI. url)
        host (some-> (.getHost uri) str/lower-case)]
    (boolean (and host (= "https" (.getScheme uri))
                  (some #(or (= host %) (str/ends-with? host (str "." %))) hosts)))))

(defn fetch
  "A stored photo's {:status 200 :type :bytes}, or just a {:status}: 404 when the site no longer
   has it, 502 when it can't be fetched now."
  [{:keys [client config]} {:keys [source source_url]}]
  (let [{:keys [hosts size timeout-ms]} (:photos config)
        url (p/photo-url (registry/create source {:config config}) source_url size)]
    (if-not (allowed? hosts url)
      (do (log/warn "Photo isn't on a photo host" url) {:status 404})
      (let [{:keys [status headers body error]}
            (try (hc/get url {:http-client client :as :byte-array :throw-exceptions? false :timeout timeout-ms
                              :headers {"User-Agent" (get-in config [:crawl :user-agent])}})
                 (catch java.io.IOException e {:error e}))
            type (some-> (get headers "content-type") str/lower-case)]
        (cond
          (and (= 200 status) (some-> type (str/starts-with? "image/"))) {:status 200 :type type :bytes body}
          (#{404 410} status) {:status 404}
          :else (do (log/warn "Photo fetch failed" {:status status :type type :error (some-> error str)})
                    {:status 502}))))))
