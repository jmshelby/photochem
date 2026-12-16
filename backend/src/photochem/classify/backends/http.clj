(ns photochem.classify.backends.http
  "Escape hatch: POST the image to any service that answers with our Classification JSON
   ({category subtype exterior has_text confidence}). Good for a Python CLIP/SigLIP sidecar
   or a fine-tuned model. Config: {:url :image-width :timeout-ms}"
  (:require [hato.client :as hc]
            [photochem.classify.protocol :as p]
            [photochem.classify.vlm :as vlm]
            [photochem.util :as u]))

(defrecord HttpClassifier [id url image-width timeout-ms]
  p/Classifier
  (classify [_ photo image-bytes ctx]
    (let [resp (hc/post url {:body (u/->json {:photo_id (:_id photo)
                                              :image_base64 (vlm/image-b64 image-bytes image-width)
                                              :source_labels (:source_labels photo)
                                              :context ctx})
                             :content-type :json :as :string
                             :timeout (or timeout-ms 60000) :throw-exceptions? false})]
      (when-not (= 200 (:status resp))
        (throw (ex-info (str "Classifier service HTTP " (:status resp)) {:body (:body resp)})))
      (let [m (u/<-json (:body resp))
            r (-> (select-keys m [:category :subtype :exterior :has_text :confidence])
                  (update :confidence #(double (or % 0.5)))
                  (update :subtype #(or % "none"))
                  (update :exterior boolean)
                  (update :has_text boolean))]
        (if (p/valid? r) r (throw (ex-info "Invalid classification from service" {:problems (p/explain r)})))))))

(defn create [id {:keys [url image-width timeout-ms]}]
  (->HttpClassifier id url image-width timeout-ms))
