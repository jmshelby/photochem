(ns photochem.api.routes
  (:require [clojure.java.io :as io]
            [photochem.api.common :as c]
            [photochem.db :as db]
            [photochem.photos.store :as store]))

(defn photo-file [request]
  (let [photo (db/find-by-id (c/mongo request) :photos (get-in request [:path-params :id]))
        f (some->> (:path photo) (store/file-for (get-in (c/config request) [:photos :dir])))]
    (if (and f (.exists ^java.io.File f))
      {:status 200
       :headers {"Content-Type" "image/jpeg" "Cache-Control" "private, max-age=86400"}
       :body f}
      (c/not-found))))

(defn health [request]
  (db/ping (c/mongo request))
  (c/json {:ok true}))

(defn routes [_sys]
  #{["/health" :get health :route-name ::health]
    ["/internal/photos/:id/file" :get photo-file :route-name ::photo-file]})

(comment io/file)
